package com.linktv.phone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;
import android.view.WindowMetrics;
import android.view.WindowManager;

import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 前台服务:MediaProjection 录屏 → MediaCodec H.264 硬编 → TCP 推流到电视。
 * 帧格式与电视端约定一致:4 字节大端长度 + Annex B access unit,关键帧前带 SPS+PPS。
 */
public class ScreenCastService extends Service {

    public static final String ACTION_STOP = "stop";
    public static final String ACTION_AUDIO = "audio";
    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_RESULT_DATA = "result_data";
    public static final String EXTRA_HOST = "host";
    public static final String EXTRA_AUDIO_ON = "audio_on";
    public static final String EXTRA_PIN = "pin";
    public static final int PORT = 28900;
    public static final int AUDIO_PORT = 28901;

    private static final String CHANNEL_ID = "linktv_cast";
    private static final int NOTIFICATION_ID = 100;
    private static final int MAX_DIMENSION = 1980; // 电视 MTK 解码器 60fps 预算内的最大尺寸
    private static final int BIT_RATE = 24_000_000;
    private static final int FRAME_RATE = 60;
    private static final int I_FRAME_INTERVAL = 1;

    public interface Listener {
        void onStatus(String message);
    }

    private static volatile Listener listener;
    private static volatile boolean casting = false;
    /** 状态栏高度(手机端 inset),随 MainActivity 布局更新。 */
    public static volatile int insetTop = 0;

    public static void setListener(Listener l) {
        listener = l;
    }

    /** 供 UI 查询服务是否在投屏(修复旋转重建 Activity 后按钮状态错乱)。 */
    public static boolean isCasting() {
        return casting;
    }

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile boolean stopping = false;

    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private MediaCodec encoder;
    private volatile Surface inputSurface;

    // ===== GL 采集中转:VD → SurfaceTexture → EGL → 编码器,并把帧率硬帽在 ~60fps =====
    private HandlerThread glThread;
    private volatile Handler glHandler;
    private SurfaceTexture captureTexture;
    private volatile Surface captureSurface;
    private android.opengl.EGLDisplay eglDisplay;
    private android.opengl.EGLContext eglContext;
    private EGLConfig eglConfig;
    private EGLSurface eglEncoderSurface;
    private int glProgram;
    private int captureTexId;
    private volatile boolean glReady;
    private volatile int glGeneration = 0;
    private long lastDrawMs;
    private ByteBuffer glQuad;
    private long frameAvailCount = 0;
    private long pumpCount = 0;
    private Thread castThread;
    private byte[] sps; // Annex B
    private byte[] pps; // Annex B
    private long sentFrames = 0;
    private int castWidth;
    private int castHeight;
    private int castCropTop;
    private String castHost;
    private int pin; // 接收端 UDP 发现应答中携带的配对码
    private Socket activeSocket;
    private volatile boolean pendingRotation = false;
    private boolean listenerRegistered = false;
    private int lastRotation = -1;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object restartLock = new Object();
    private int builtRotation = -1;
    private volatile int surfaceGeneration = 0;
    private volatile int retries = 0;
    private volatile boolean streamConnected = false;
    private long lastPollFrames = 0;
    private int stallTicks = 0;
    private long pollTicks = 0;
    // 损伤发生器:1px 近全透明悬浮窗周期性微调 alpha,持续制造显示损伤,
    // 使 ColorOS 镜像合成器在静止屏上也不停摆(根治旋转后锁存动画帧)
    private android.view.View damageOverlay;
    private Runnable damageToggle;

    // ===== 声音投屏(AudioPlaybackCapture → AAC → 独立 TCP 28901)=====
    private volatile boolean audioEnabled = true; // 用户开关
    private volatile boolean audioRunning = false;
    private AudioRecord audioRecord;
    private MediaCodec audioEncoder;
    private Thread audioThread;
    private Socket audioSocket;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(intent.getAction())) {
            stopCasting();
            return START_NOT_STICKY;
        }
        if (ACTION_AUDIO.equals(intent.getAction())) {
            audioEnabled = intent.getBooleanExtra(EXTRA_AUDIO_ON, false);
            syncAudio();
            return START_NOT_STICKY;
        }
        if (!running.compareAndSet(false, true)) {
            return START_NOT_STICKY;
        }
        stopping = false;
        casting = true;

        createChannel();
        Notification notification = buildNotification("连接电视中…");
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }

        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        String host = intent.getStringExtra(EXTRA_HOST);
        pin = intent.getIntExtra(EXTRA_PIN, 0);
        if (resultData == null || host == null) {
            post("投屏参数缺失");
            stopCasting();
            return START_NOT_STICKY;
        }
        MediaProjectionManager manager =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        try {
            projection = manager.getMediaProjection(resultCode, resultData);
        } catch (SecurityException e) {
            post("获取屏幕录制权限失败: " + e.getMessage());
            stopCasting();
            return START_NOT_STICKY;
        }
        startCast(host);
        audioEnabled = intent.getBooleanExtra(EXTRA_AUDIO_ON, true);
        syncAudio();
        return START_NOT_STICKY;
    }

    /** 对齐声音开关与实际运行状态(需已有投影授权)。 */
    private void syncAudio() {
        if (audioEnabled && projection != null && !audioRunning) {
            startAudio();
        } else if (!audioEnabled && audioRunning) {
            stopAudio();
        }
    }

    /** 捕获其他应用的媒体声音 → AAC 编码 → 独立通道发送到电视 28901。 */
    private void startAudio() {
        if (audioRunning) {
            return;
        }
        audioRunning = true;
        final String host = castHost;
        audioThread = new Thread(() -> {
            AudioRecord record = null;
            MediaCodec encoder = null;
            Socket socket = null;
            try {
                AudioPlaybackCaptureConfiguration cfg =
                        new AudioPlaybackCaptureConfiguration.Builder(projection)
                                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                                .build();
                AudioFormat fmt = new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(48000)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .build();
                int minBuf = AudioRecord.getMinBufferSize(48000,
                        AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                record = new AudioRecord.Builder()
                        .setAudioFormat(fmt)
                        .setBufferSizeInBytes(Math.max(minBuf * 2, 16384))
                        .setAudioPlaybackCaptureConfig(cfg)
                        .build();
                record.startRecording();

                MediaFormat af = MediaFormat.createAudioFormat("audio/mp4a-latm", 48000, 2);
                af.setInteger(MediaFormat.KEY_AAC_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                af.setInteger(MediaFormat.KEY_BIT_RATE, 128_000);
                af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536);
                encoder = MediaCodec.createEncoderByType("audio/mp4a-latm");
                encoder.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                encoder.start();

                socket = new Socket();
                socket.connect(new java.net.InetSocketAddress(host, AUDIO_PORT), 4000);
                socket.setTcpNoDelay(true);
                audioSocket = socket;
                DataOutputStream aOut = new DataOutputStream(socket.getOutputStream());
                aOut.write('L');
                aOut.write('T');
                aOut.write('A');
                aOut.write('2');
                aOut.writeShort(48000);
                aOut.writeShort(2);
                aOut.writeInt(pin);
                aOut.flush();
                post("声音投屏已开启");

                byte[] pcmBuf = new byte[2048];
                MediaCodec.BufferInfo aInfo = new MediaCodec.BufferInfo();
                long ptsUs = 0;
                while (audioRunning && !stopping) {
                    int n = record.read(pcmBuf, 0, pcmBuf.length);
                    if (n <= 0) {
                        continue;
                    }
                    // 全零静音不编码不发送:手机停止播放后,电视小缓冲排空即静音
                    boolean silent = true;
                    for (int i = 0; i < n; i += 2) {
                        if (pcmBuf[i] != 0 || pcmBuf[i + 1] != 0) {
                            silent = false;
                            break;
                        }
                    }
                    if (silent) {
                        continue;
                    }
                    int inIdx = encoder.dequeueInputBuffer(10_000);
                    if (inIdx >= 0) {
                        ByteBuffer bb = encoder.getInputBuffer(inIdx);
                        bb.clear();
                        bb.put(pcmBuf, 0, n);
                        ptsUs += (long) (n / 4) * 1_000_000L / 48000;
                        encoder.queueInputBuffer(inIdx, 0, n, ptsUs, 0);
                    }
                    long deadline = System.currentTimeMillis() + 30;
                    while (System.currentTimeMillis() < deadline) {
                        int outIdx = encoder.dequeueOutputBuffer(aInfo, 0);
                        if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            ByteBuffer csd = encoder.getOutputFormat().getByteBuffer("csd-0");
                            if (csd != null) {
                                byte[] c = new byte[csd.remaining()];
                                csd.get(c);
                                aOut.writeShort(c.length);
                                aOut.write(c);
                                aOut.flush();
                            }
                        } else if (outIdx >= 0) {
                            ByteBuffer ob = encoder.getOutputBuffer(outIdx);
                            if (ob != null && aInfo.size > 0) {
                                byte[] frame = new byte[aInfo.size];
                                ob.position(aInfo.offset);
                                ob.get(frame);
                                aOut.writeShort(frame.length);
                                aOut.write(frame);
                                aOut.flush();
                            }
                            encoder.releaseOutputBuffer(outIdx, false);
                        } else {
                            break;
                        }
                    }
                }
            } catch (Exception e) {
                if (!stopping && audioEnabled) {
                    post("声音中断: " + e.getMessage());
                }
            } finally {
                audioRunning = false;
                audioSocket = null;
                if (record != null) {
                    try {
                        record.stop();
                    } catch (Exception ignored) {
                        // 资源清理/可选能力探测，失败可安全忽略
                    }
                    record.release();
                }
                if (encoder != null) {
                    try {
                        encoder.stop();
                    } catch (Exception ignored) {
                        // 资源清理/可选能力探测，失败可安全忽略
                    }
                    try {
                        encoder.release();
                    } catch (Exception ignored) {
                        // 资源清理/可选能力探测，失败可安全忽略
                    }
                }
                if (socket != null) {
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                        // 资源清理/可选能力探测，失败可安全忽略
                    }
                }
                if (audioEnabled && !stopping) {
                    post("声音投屏已关闭");
                }
            }
        }, "LinkCast-Audio");
        audioThread.start();
    }

    /** 停止声音:置停标志并关闭 socket 唤醒阻塞,资源由音频线程自身释放。 */
    private void stopAudio() {
        audioRunning = false;
        Socket s = audioSocket;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
                // 资源清理/可选能力探测，失败可安全忽略
            }
        }
        Thread t = audioThread;
        if (t != null) {
            t.interrupt();
        }
    }

    private void startCast(String host) {
        castHost = host;
        registerRotationListener();
        if (!buildPipeline()) {
            stopCasting();
        }
    }

    /**
     * 创建/重建编码管线。VirtualDisplay 每次授权只允许创建一次
     * (Android 14+ 单次创建限制),旋转时走 resize + 换绑 Surface 的路径。
     */
    private boolean buildPipeline() {
        try {
            if (virtualDisplay == null) {
                // Android 14+ 要求:开始采集前必须注册回调,否则 createVirtualDisplay 抛异常
                projection.registerCallback(new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        post("屏幕录制被系统终止");
                        stopCasting();
                    }
                }, null);
            }

            int[] size = targetSize();
            int width = size[0];
            int height = size[1];
            castWidth = width;
            castHeight = height;
            // 不裁剪:完整镜像整个手机屏幕(含状态栏,实测可捕获)。
            // 注意:全屏主题的应用不绘制状态栏区域,该区域镜像为黑(手机上同样看不到内容)
            castCropTop = 0;
            // 编码器一就绪即认领当前方向,避免轮询在重建窗口内看到旧值而误杀新连接
            builtRotation = currentRotation();

            MediaFormat format = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL);
            try {
                format.setInteger("max-bframes", 0); // B 帧增加延迟
            } catch (Exception ignored) {
                // 资源清理/可选能力探测，失败可安全忽略
            }
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    format.setInteger(MediaFormat.KEY_LATENCY, 0);
                } catch (Exception ignored) {
                    // 资源清理/可选能力探测，失败可安全忽略
                }
            }

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            Surface inputSurface = encoder.createInputSurface();
            this.inputSurface = inputSurface;
            encoder.start();

            if (virtualDisplay == null) {
                // 首次:GL 采集中转异步初始化(EGL+SurfaceTexture),完成后创建 VD 并推流
                glEnsureThread();
                final int gen = ++glGeneration;
                final int w = width;
                final int h = height;
                glHandler.post(() -> {
                    if (gen != glGeneration || stopping) {
                        return;
                    }
                    try {
                        glInit(w, h);
                        startVirtualDisplayAndStream(w, h);
                    } catch (Throwable t) {
                        Log.e("LinkCast", "GL pipeline failed", t);
                        post("启动失败: " + t.getMessage());
                        stopCasting();
                    }
                });
            } else {
                // 旋转重建:实测 ColorOS 对复用的 SurfaceTexture 在旋转后不刷新合成变换,
                // 会产出"旋转 90° 的旧方向内容缩在小框里"的错误帧。必须整套重建采集
                // 消费者(新纹理+新 SurfaceTexture+新 Surface),强制按当前方向重新合成
                final int w = width;
                final int h = height;
                glHandler.post(() -> {
                    if (stopping || captureTexture == null) {
                        return;
                    }
                    try {
                        eglBindWindowSurface();
                        recreateCaptureTexture(w, h);
                        glReady = true; // releaseEncoder 已置 false,重建后必须恢复泵帧
                        int dpi = getResources().getDisplayMetrics().densityDpi;
                        virtualDisplay.resize(w, h, dpi);
                        virtualDisplay.setSurface(null);
                        virtualDisplay.setSurface(captureSurface);
                        startStreamAfterPipeline(w, h);
                    } catch (Throwable t) {
                        Log.e("LinkCast", "rotation rebuild failed", t);
                        post("重建失败: " + t.getMessage());
                        stopCasting();
                    }
                });
            }
            return true;
        } catch (Exception e) {
            Log.e("LinkCast", "buildPipeline failed", e);
            post("启动失败: " + e.getMessage());
            return false;
        }
    }

    private void streamLoop(String host, int port) {
        try (Socket socket = new Socket()) {
            activeSocket = socket; // 连接前挂上,旋转触发时可及时中断
            socket.connect(new java.net.InetSocketAddress(InetAddress.getByName(host), port), 4000);
            socket.setTcpNoDelay(true);
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            // 协议头 v1.4:"LTV3" + u16 宽 + u16 高 + u16 顶部裁剪 + u32 配对码(大端)
            out.write('L');
            out.write('T');
            out.write('V');
            out.write('3');
            out.writeShort(castWidth);
            out.writeShort(castHeight);
            out.writeShort(castCropTop);
            out.writeInt(pin);
            out.flush();
            streamConnected = true;
            post("已连接电视,投屏中");
            // 连接看门狗:阻塞读对端(不碰编码器)。电视端断开时 FIN/RST 会立刻
            // 唤醒它,由它关闭 socket;streamLoop 每次循环检测 isClosed() 自行退出重连。
            Thread watchdog = new Thread(() -> {
                try {
                    socket.setSoTimeout(1000);
                    java.io.InputStream in = socket.getInputStream();
                    while (!stopping && !socket.isClosed()) {
                        try {
                            int r = in.read();
                            if (r == -1) {
                                break; // 对端正常关闭(FIN)
                            }
                        } catch (java.net.SocketTimeoutException te) {
                            // 空闲超时:连接仍活着,继续守候
                        } catch (IOException e) {
                            break; // 真正的连接错误(RST 等)
                        }
                    }
                } catch (IOException e) {
                    Log.w("LinkCast", "watchdog 读取异常: " + e.getMessage());
                }
                try {
                    socket.close();
                } catch (IOException e) {
                    Log.d("LinkCast", "watchdog socket 关闭异常: " + e.getMessage());
                }
            }, "LinkCast-Watch");
            watchdog.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (!stopping) {
                // 静止屏无帧时本循环只在等编码器输出,socket.close() 不会唤醒它:
                // 必须显式感知旋转重建请求与连接关闭,否则卡死(实测踩坑)
                if (pendingRotation || socket.isClosed()) {
                    break;
                }
                int index = encoder.dequeueOutputBuffer(info, 10_000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    captureCsd(encoder.getOutputFormat().getByteBuffer("csd-0"),
                            encoder.getOutputFormat().getByteBuffer("csd-1"));
                    continue;
                }
                if (index < 0) {
                    continue;
                }
                ByteBuffer buffer = encoder.getOutputBuffer(index);
                if (buffer != null && info.size > 0) {
                    byte[] data = new byte[info.size];
                    buffer.position(info.offset);
                    buffer.get(data, 0, info.size);
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    captureCsd(data);
                } else {
                    boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    if (key && (sps == null || pps == null)) {
                        // 参数集未就绪的关键帧:从输出格式补取 csd,
                        // 仍缺则丢弃本帧(裸关键帧对端无法解码),等下个关键帧
                        MediaFormat of = encoder.getOutputFormat();
                        captureCsd(of.getByteBuffer("csd-0"), of.getByteBuffer("csd-1"));
                        if (sps == null || pps == null) {
                            post("关键帧缺 SPS/PPS,请求立即关键帧");
                            requestIdrFrame();
                            encoder.releaseOutputBuffer(index, false);
                            continue;
                        }
                    }
                    sendAccessUnit(out, data, key);
                }
                }
                encoder.releaseOutputBuffer(index, false);
            }
        } catch (IOException e) {
            if (!stopping) {
                post("连接电视失败: " + e.getMessage());
            }
            } catch (Exception e) {
                String msg = String.valueOf(e.getMessage());
                if (!stopping && !msg.contains("cancelled")) {
                    // stop() 取消挂起 dequeue 属重建常规路径,静默走重连即可
                    post("编码异常: " + msg);
                }
            } finally {
            streamConnected = false;
            post("投屏已结束");
            activeSocket = null;
            if (pendingRotation) {
                pendingRotation = false;
                restartPipeline(); // 旋转后按新分辨率重建并重连
            } else if (!stopping && retries < 5) {
                // 非用户停止的意外断流:退避后自动重连(电视端重启/瞬时故障自愈)
                retries++;
                post("连接中断,自动重连(" + retries + "/5)…");
                try {
                    android.os.SystemClock.sleep(2000);
                } catch (Exception e) {
                    Log.w("LinkCast", "重连退避被中断: " + e.getMessage());
                }
                restartPipeline();
            } else {
                if (!stopping) {
                    post("多次重连失败,已停止投屏");
                }
                stopCasting();
            }
        }
    }

    private void sendAccessUnit(DataOutputStream out, byte[] data, boolean keyFrame)
            throws IOException {
        List<byte[]> nals = splitToNals(data);
        if (nals.isEmpty()) {
            return;
        }
        int total = 0;
        if (keyFrame) {
            if (sps != null) {
                total += sps.length;
            }
            if (pps != null) {
                total += pps.length;
            }
        }
        for (byte[] nal : nals) {
            total += nal.length;
        }
        byte[] accessUnit = new byte[total];
        int pos = 0;
        if (keyFrame && sps != null) {
            System.arraycopy(sps, 0, accessUnit, pos, sps.length);
            pos += sps.length;
        }
        if (keyFrame && pps != null) {
            System.arraycopy(pps, 0, accessUnit, pos, pps.length);
            pos += pps.length;
        }
        for (byte[] nal : nals) {
            System.arraycopy(nal, 0, accessUnit, pos, nal.length);
            pos += nal.length;
        }
        out.writeInt(accessUnit.length);
        out.write(accessUnit);
        out.flush();
        sentFrames++;
        retries = 0;
        if (sentFrames % 90 == 0) {
            post("投屏中 · 已发送 " + sentFrames + " 帧");
        }
    }

    /** 编码器输出格式变化时拿到的 csd(ByteBuffer 形态,可能带 AVCC 前缀或起始码)。 */
    private void captureCsd(ByteBuffer csd0, ByteBuffer csd1) {
        if (csd0 != null) {
            sps = csdToAnnexB(csd0);
        }
        if (csd1 != null) {
            pps = csdToAnnexB(csd1);
        }
    }

    /** 编码器以 CODEC_CONFIG 缓冲输出的 csd(SPS+PPS 拼在一起)。 */
    private void captureCsd(byte[] data) {
        for (byte[] nal : splitToNals(data)) {
            if (nal.length < 5) {
                continue;
            }
            int type = nal[4] & 0x1F;
            if (type == 7) {
                sps = nal;
            } else if (type == 8) {
                pps = nal;
            }
        }
    }

    private static byte[] csdToAnnexB(ByteBuffer buf) {
        ByteBuffer duplicate = buf.duplicate();
        byte[] data = new byte[duplicate.remaining()];
        duplicate.get(data);
        List<byte[]> nals = splitToNals(data);
        if (nals.size() == 1) {
            return nals.get(0);
        }
        if (nals.isEmpty()) {
            return data; // 无法解析,交由电视端容错
        }
        int total = 0;
        for (byte[] nal : nals) {
            total += nal.length;
        }
        byte[] out = new byte[total];
        int pos = 0;
        for (byte[] nal : nals) {
            System.arraycopy(nal, 0, out, pos, nal.length);
            pos += nal.length;
        }
        return out;
    }

    /** 编码器输出存在两种封装:AnnexB(起始码,如高通 C2)或 AVCC(长度前缀),统一切成带起始码的 NAL 列表。 */
    private static List<byte[]> splitToNals(byte[] data) {
        List<byte[]> out = new ArrayList<>();
        if (startCodeLengthAt(data, 0) > 0) {
            int pos = 0;
            while (pos < data.length) {
                int sc = startCodeLengthAt(data, pos);
                if (sc == 0) {
                    pos++;
                    continue;
                }
                int next = findNextStartCode(data, pos + 3);
                out.add(slice(data, pos, next));
                pos = next;
            }
        } else {
            splitAvcc(data, out);
        }
        return out;
    }

    private static int startCodeLengthAt(byte[] data, int offset) {
        int n = data.length;
        if (offset + 3 > n || data[offset] != 0 || data[offset + 1] != 0) {
            return 0;
        }
        if (data[offset + 2] == 1) {
            return 3;
        }
        if (offset + 4 <= n && data[offset + 2] == 0 && data[offset + 3] == 1) {
            return 4;
        }
        return 0;
    }

    private static int findNextStartCode(byte[] data, int from) {
        for (int i = from; i < data.length - 2; i++) {
            if (startCodeLengthAt(data, i) > 0) {
                return i;
            }
        }
        return data.length;
    }

    private static byte[] slice(byte[] data, int start, int end) {
        byte[] out = new byte[end - start];
        System.arraycopy(data, start, out, 0, out.length);
        return out;
    }

    /** 把 AVCC 数据(4 字节长度前缀逐 NAL)切成带 00 00 00 01 起始码的 NAL 列表。 */
    private static void splitAvcc(byte[] data, List<byte[]> out) {
        int pos = 0;
        while (pos + 4 <= data.length) {
            long len = ((data[pos] & 0xFFL) << 24) | ((data[pos + 1] & 0xFFL) << 16)
                    | ((data[pos + 2] & 0xFFL) << 8) | (data[pos + 3] & 0xFFL);
            if (len <= 0 || len > 5 * 1024 * 1024) {
                return; // 疑似非 AVCC 格式
            }
            pos += 4;
            if (pos + len > data.length) {
                return;
            }
            byte[] nal = new byte[(int) len + 4];
            nal[2] = 0;
            nal[3] = 1;
            System.arraycopy(data, pos, nal, 4, (int) len);
            out.add(nal);
            pos += len;
        }
    }

    /** 目标编码尺寸:跟随当前方向族(0=竖屏,1=横屏),最长边不超过上限,宽高取偶。 */
    private int[] targetSize() {
        WindowManager wm = getSystemService(WindowManager.class);
        WindowMetrics metrics = wm.getMaximumWindowMetrics();
        int rw = metrics.getBounds().width();
        int rh = metrics.getBounds().height();
        boolean contentLandscape = currentRotation() == 1;
        if (contentLandscape != (rw > rh)) {
            int t = rw;
            rw = rh;
            rh = t;
        }
        int max = Math.max(rw, rh);
        double scale = max > MAX_DIMENSION ? (double) MAX_DIMENSION / max : 1.0;
        int w = (int) Math.round(rw * scale) & ~1;
        int h = (int) Math.round(rh * scale) & ~1;
        return new int[]{w, h};
    }

    private void stopCasting() {
        casting = false;
        if (!running.compareAndSet(true, false)) {
            stopSelf();
            return;
        }
        stopping = true;
        new Thread(() -> {
            if (castThread != null) {
                try {
                    castThread.join(1500);
                } catch (InterruptedException ignored) {
                    // 资源清理/可选能力探测，失败可安全忽略
                }
            }
            releaseAll();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }, "LinkCast-Stop").start();
    }

    /** 创建虚拟屏并启动推流(GL 初始化完成后的续篇)。 */
    private void startVirtualDisplayAndStream(int width, int height) {
        int dpi = getResources().getDisplayMetrics().densityDpi;
        virtualDisplay = projection.createVirtualDisplay(
                "LinkCast", width, height, dpi, 0, captureSurface, null, null);
        // 部分系统(含 ColorOS)在屏幕静止时不向虚拟屏发首帧:
        // 切换一次 Surface 强制整屏重绘,保证首帧立即产出
        virtualDisplay.setSurface(null);
        virtualDisplay.setSurface(captureSurface);
        attachDamageOverlay();
        startStreamAfterPipeline(width, height);
    }

    /** 1px 近全透明悬浮窗,周期性微调 alpha 强制显示合成持续发生。用户未授权悬浮窗时跳过。 */
    private void attachDamageOverlay() {
        if (!android.provider.Settings.canDrawOverlays(this) || damageOverlay != null) {
            return;
        }
        try {
            damageOverlay = new android.view.View(this);
            damageOverlay.setBackgroundColor(0x01000000);
            WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                    1, 1,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    android.graphics.PixelFormat.TRANSLUCENT);
            p.x = 0;
            p.y = 0;
            p.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
            WindowManager wm = getSystemService(WindowManager.class);
            wm.addView(damageOverlay, p);
            damageToggle = new Runnable() {
                @Override
                public void run() {
                    if (!running.get() || damageOverlay == null) {
                        return;
                    }
                    damageOverlay.setAlpha(
                            damageOverlay.getAlpha() > 0.5f ? 0.4f : 0.6f);
                    mainHandler.postDelayed(this, 500);
                }
            };
            mainHandler.post(damageToggle);
            Log.i("LinkCast", "损伤发生器已挂载");
        } catch (Exception e) {
            Log.e("LinkCast", "overlay attach failed", e);
            damageOverlay = null;
        }
    }

    private void detachDamageOverlay() {
        if (damageToggle != null) {
            mainHandler.removeCallbacks(damageToggle);
            damageToggle = null;
        }
        if (damageOverlay != null) {
            try {
                getSystemService(WindowManager.class).removeView(damageOverlay);
            } catch (Exception ignored) {
                // 资源清理/可选能力探测，失败可安全忽略
            }
            damageOverlay = null;
        }
    }

    /** 推流线程启动 + 帧流看门狗(1.5s 请求 IDR,3s 单次重绘兜底)。 */
    private void startStreamAfterPipeline(int width, int height) {
        post("编码 " + width + "x" + height + " · 连接 " + castHost);
        castThread = new Thread(() -> streamLoop(castHost, PORT), "LinkCast-Sender");
        castThread.start();
        builtRotation = currentRotation();
        final int gen = ++surfaceGeneration;
        final long base = sentFrames;
        // 旋转动画的最后一帧往往不被合成(静态屏无损伤),电视会锁存半程小尺寸帧。
        // 缓冲尺寸微调可迫使生产端重新渲染当前内容(强制定格帧);
        // 800ms(动画已结束)微调一次,2.5s 后若仍无帧再补一次 + 关键帧请求
        mainHandler.postDelayed(() -> {
            if (gen == surfaceGeneration && !stopping) {
                forceFreshFrame(width, height);
            }
        }, 800);
        mainHandler.postDelayed(() -> {
            if (gen == surfaceGeneration && sentFrames <= base && !stopping) {
                requestIdrFrame();
                forceFreshFrame(width, height);
            }
        }, 2500);
    }

    /** 缓冲尺寸微调:强制生产端按新尺寸重新渲染当前显示内容,产出"现在"的帧。 */
    private void forceFreshFrame(int width, int height) {
        if (captureTexture == null || virtualDisplay == null || captureSurface == null) {
            return;
        }
        virtualDisplay.setSurface(null);
        captureTexture.setDefaultBufferSize(width, height + 2);
        virtualDisplay.setSurface(captureSurface);
        mainHandler.postDelayed(() -> {
            if (!stopping && virtualDisplay != null && captureTexture != null) {
                captureTexture.setDefaultBufferSize(width, height);
                virtualDisplay.setSurface(null);
                virtualDisplay.setSurface(captureSurface);
            }
        }, 300);
    }

    // ===== GL 采集中转实现 =====

    private void glEnsureThread() {
        if (glThread == null) {
            glThread = new HandlerThread("LinkCast-GL");
            glThread.start();
            glHandler = new Handler(glThread.getLooper());
        }
    }

    private static final String GL_VERTEX_SHADER =
            "attribute vec2 aPos;\n"
                    + "uniform mat4 uTexMatrix;\n"
                    + "varying vec2 vUV;\n"
                    + "void main() {\n"
                    + "  vUV = (uTexMatrix * vec4((aPos + 1.0) / 2.0, 0.0, 1.0)).xy;\n"
                    + "  gl_Position = vec4(aPos, 0.0, 1.0);\n"
                    + "}\n";

    private static final String GL_FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
                    + "precision mediump float;\n"
                    + "uniform samplerExternalOES uTex;\n"
                    + "varying vec2 vUV;\n"
                    + "void main() {\n"
                    + "  gl_FragColor = texture2D(uTex, vUV);\n"
                    + "}\n";

    /** EGL 上下文 + 采集纹理 + 着色器(仅首次;异常时整体停止投屏)。 */
    private void glInit(int width, int height) {
        if (eglDisplay == null) {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) {
                throw new IllegalStateException("eglInitialize 失败");
            }
            int[] cfgAttribs = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                0x3142, 1, // EGL_RECORDABLE_ANDROID:编码器 surface 必需
                EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] num = new int[1];
            if (!EGL14.eglChooseConfig(eglDisplay, cfgAttribs, 0, configs, 0,
                    configs.length, num, 0) || num[0] < 1) {
                throw new IllegalStateException("eglChooseConfig 失败");
            }
            eglConfig = configs[0];
            int[] ctxAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig,
                    EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
            if (eglContext == EGL14.EGL_NO_CONTEXT) {
                throw new IllegalStateException("eglCreateContext 失败");
            }
        }
        // 必须先 MakeCurrent,再创建任何 GL 对象(纹理/着色器),否则全是空操作
        eglBindWindowSurface();
        if (captureTexture == null) {
            int[] tex = new int[1];
            GLES20.glGenTextures(1, tex, 0);
            captureTexId = tex[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, captureTexId);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            glQuad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder());
            glQuad.putFloat(-1f).putFloat(-1f).putFloat(1f).putFloat(-1f)
                    .putFloat(-1f).putFloat(1f).putFloat(1f).putFloat(1f);
            glQuad.flip();
            glProgram = buildGlProgram();
        }
        captureTexture = new SurfaceTexture(captureTexId);
        captureTexture.setDefaultBufferSize(width, height);
        captureSurface = new Surface(captureTexture);
        captureTexture.setOnFrameAvailableListener(st -> {
            frameAvailCount++;
            if (frameAvailCount <= 3 || frameAvailCount % 120 == 0) {
                Log.i("LinkCast", "onFrameAvailable #" + frameAvailCount);
            }
            if (glReady) {
                glHandler.post(this::glPump);
            }
        }, glHandler);
        glReady = true;
    }

    private int buildGlProgram() {
        int vs = GLES20.glCreateShader(GLES20.GL_VERTEX_SHADER);
        GLES20.glShaderSource(vs, GL_VERTEX_SHADER);
        GLES20.glCompileShader(vs);
        int fs = GLES20.glCreateShader(GLES20.GL_FRAGMENT_SHADER);
        GLES20.glShaderSource(fs, GL_FRAGMENT_SHADER);
        GLES20.glCompileShader(fs);
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vs);
        GLES20.glAttachShader(program, fs);
        GLES20.glLinkProgram(program);
        int[] status = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0);
        if (status[0] == 0) {
            throw new IllegalStateException("着色器链接失败: "
                    + GLES20.glGetProgramInfoLog(program));
        }
        return program;
    }

    /** 为(新)编码器输入面重建 EGL window surface 并绑定当前上下文。 */
    private void eglBindWindowSurface() {
        if (eglDisplay == null || inputSurface == null) {
            return;
        }
        if (eglEncoderSurface != null) {
            EGL14.eglDestroySurface(eglDisplay, eglEncoderSurface);
            eglEncoderSurface = null;
        }
        eglEncoderSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig,
                inputSurface, new int[]{EGL14.EGL_NONE}, 0);
        if (eglEncoderSurface == null) {
            throw new IllegalStateException("eglCreateWindowSurface 失败");
        }
        EGL14.eglMakeCurrent(eglDisplay, eglEncoderSurface, eglEncoderSurface, eglContext);
    }

    private void eglDestroyWindowSurfaceOnly() {
        try {
            if (eglEncoderSurface != null && eglDisplay != null) {
                EGL14.eglDestroySurface(eglDisplay, eglEncoderSurface);
            }
        } catch (Throwable ignored) {
            // 资源清理/可选能力探测，失败可安全忽略
        }
        eglEncoderSurface = null;
    }

    /** 整套重建采集消费者:新纹理 + 新 SurfaceTexture + 新 Surface(修 ColorOS 旋转合成不刷新)。 */
    private void recreateCaptureTexture(int width, int height) {
        if (captureTexture != null) {
            captureTexture.release();
            captureTexture = null;
        }
        if (captureSurface != null) {
            captureSurface.release();
            captureSurface = null;
        }
        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        captureTexId = tex[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, captureTexId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        captureTexture = new SurfaceTexture(captureTexId);
        captureTexture.setDefaultBufferSize(width, height);
        captureSurface = new Surface(captureTexture);
        captureTexture.setOnFrameAvailableListener(st -> {
            if (glReady) {
                glHandler.post(this::glPump);
            }
        }, glHandler);
    }

    /** 帧泵:总是排空采集纹理(防生产端阻塞死锁),但绘制+编码每 14ms 至多一次(≈60fps 硬帽)。 */
    private void glPump() {
        if (!glReady || captureTexture == null) {
            return;
        }
        try {
            // 关键:updateTexImage 必须每次都执行。跳过它会让生产端缓冲耗尽而阻塞,
            // onFrameAvailable 从此不再回调,整条采集链永久死锁。
            captureTexture.updateTexImage();
            pumpCount++;
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - lastDrawMs < 14) {
                return; // 只跳过编码绘制,纹理内容会被下一次 updateTexImage 覆盖
            }
            lastDrawMs = now;
            float[] mtx = new float[16];
            captureTexture.getTransformMatrix(mtx);
            GLES20.glUseProgram(glProgram);
            GLES20.glUniformMatrix4fv(
                    GLES20.glGetUniformLocation(glProgram, "uTexMatrix"), 1, false, mtx, 0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, captureTexId);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(glProgram, "uTex"), 0);
            int aPos = GLES20.glGetAttribLocation(glProgram, "aPos");
            glQuad.position(0);
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, glQuad);
            GLES20.glEnableVertexAttribArray(aPos);
            GLES20.glViewport(0, 0, castWidth, castHeight);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            EGL14.eglSwapBuffers(eglDisplay, eglEncoderSurface);
        } catch (Throwable t) {
            Log.e("LinkCast", "glPump failed", t);
            glReady = false;
        }
    }

    /** 完整 GL 资源回收(仅投屏彻底停止时)。 */
    private void glTeardownAll() {
        glReady = false;
        glGeneration++;
        Handler h = glHandler;
        if (h == null) {
            return;
        }
        h.post(() -> {
            try {
                eglDestroyWindowSurfaceOnly();
                if (captureTexture != null) {
                    captureTexture.release();
                    captureTexture = null;
                }
                if (captureSurface != null) {
                    captureSurface.release();
                    captureSurface = null;
                }
                if (eglDisplay != null) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    if (eglContext != null) {
                        EGL14.eglDestroyContext(eglDisplay, eglContext);
                        eglContext = null;
                    }
                    EGL14.eglTerminate(eglDisplay);
                    eglDisplay = null;
                }
            } catch (Throwable ignored) {
                // 资源清理/可选能力探测，失败可安全忽略
            }
            if (glThread != null) {
                glThread.quitSafely();
                glThread = null;
            }
            glHandler = null;
        });
    }

    private void releaseEncoder() {
        glReady = false;
        if (glHandler != null) {
            glHandler.post(this::eglDestroyWindowSurfaceOnly);
        }
        if (encoder != null) {
            try {
                encoder.stop();
            } catch (Exception ignored) {
                // 资源清理/可选能力探测，失败可安全忽略
            }
            try {
                encoder.release();
            } catch (Exception ignored) {
                // 资源清理/可选能力探测，失败可安全忽略
            }
            encoder = null;
        }
        if (inputSurface != null) {
            try {
                inputSurface.release();
            } catch (Exception ignored) {
                // 资源清理/可选能力探测，失败可安全忽略
            }
            inputSurface = null;
        }
        sps = null;
        pps = null;
    }

    /** 屏幕旋转后以新分辨率重建编码器并重连;VirtualDisplay 只 resize 不重建。加锁防并发重建。 */
    private void restartPipeline() {
        synchronized (restartLock) {
            Log.i("LinkCast", "restartPipeline 开始 cur=" + currentRotation());
            if (stopping || projection == null) {
                stopCasting();
                return;
            }
            joinCastThread();
            releaseEncoder();
            Log.i("LinkCast", "restartPipeline 旧编码器已释放");
            if (!buildPipeline()) {
                stopCasting();
            }
        }
    }

    private void joinCastThread() {
        Thread t = castThread;
        castThread = null;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(2000);
            } catch (InterruptedException ignored) {
                // 资源清理/可选能力探测，失败可安全忽略
            }
        }
    }

    /** streamLoop 不在运行(连接空窗)时由后台线程触发重建。 */
    private void backgroundRestart() {
        new Thread(() -> {
            if (!stopping && projection != null && encoder != null
                    && currentRotation() != builtRotation) {
                restartPipeline();
            }
        }, "LinkCast-Restart").start();
    }

    private void registerRotationListener() {
        if (listenerRegistered) {
            return;
        }
        listenerRegistered = true;
        lastRotation = currentRotation();
        DisplayManager dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        dm.registerDisplayListener(displayListener, mainHandler);
        // ColorOS 部分场景旋转不回调 onDisplayChanged(实测会漏),轮询兜底
        mainHandler.postDelayed(rotationPoll, 800);
    }

    private final Runnable rotationPoll = new Runnable() {
        @Override
        public void run() {
            try {
                if (!running.get() || stopping) {
                    return;
                }
                checkRotationRestart();
                // 帧流保活:静止屏不出帧是 ColorOS 特性,但会锁存旧帧并掩盖断流,
                // ~5s 无帧先请求关键帧,仍无帧则重绘 Surface,之后每 ~10s 一次
                if (encoder != null && streamConnected) {
                    if (sentFrames == lastPollFrames) {
                        stallTicks++;
                        if (stallTicks == 6 || stallTicks % 12 == 0) {
                            requestIdrFrame();
                            forceFreshFrame(castWidth, castHeight);
                        }
                    } else {
                        stallTicks = 0;
                        retries = 0;
                    }
                    lastPollFrames = sentFrames;
                }
            } catch (Throwable t) {
                Log.e("LinkCast", "rotationPoll error", t);
            }
            // 无论如何都要续期,任何异常都不能打断轮询链
            pollTicks++;
            if (pollTicks % 20 == 0) {
                Log.i("LinkCast", "轮询存活 #" + pollTicks + " cur=" + currentRotation()
                        + " built=" + builtRotation + " pending=" + pendingRotation
                        + " enc=" + (encoder != null));
            }
            mainHandler.postDelayed(this, 800);
        }
    };

    /** 当前方向:1=横屏,0=竖屏。只区分方向族;显示旋转在重建时由 targetSize 按比例推算。
     *  注意:服务上下文的 WindowManager Display 缓存在 ColorOS 上可能永不更新(实测踩坑),
     *  必须每次从 DisplayManager 取全新 Display,并以配置方向兜底。 */
    private int currentRotation() {
        try {
            android.view.Display d = ((DisplayManager) getSystemService(DISPLAY_SERVICE))
                    .getDisplay(android.view.Display.DEFAULT_DISPLAY);
            if (d != null) {
                int r = d.getRotation();
                return (r == android.view.Surface.ROTATION_90
                        || r == android.view.Surface.ROTATION_270) ? 1 : 0;
            }
        } catch (Exception e) {
            Log.d("LinkCast", "Display 取旋转失败，走配置兜底: " + e.getMessage());
        }
        try {
            int ori = getResources().getConfiguration().orientation;
            if (ori == android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
                return 1;
            }
            if (ori == android.content.res.Configuration.ORIENTATION_PORTRAIT) {
                return 0;
            }
        } catch (Exception e) {
            Log.d("LinkCast", "配置取方向失败: " + e.getMessage());
        }
        return lastRotation == 1 ? 1 : 0;
    }

    /** 检查当前旋转是否与已建管线一致,不一致则触发重建。 */
    private void checkRotationRestart() {
        if (stopping || encoder == null || pendingRotation) {
            return; // 未在推流,或重建已在进行中
        }
        int rotation = currentRotation();
        if (rotation == builtRotation) {
            return; // 管线已是该方向
        }
        Log.i("LinkCast", "旋转触发 cur=" + rotation + " built=" + builtRotation
                + " pending=" + pendingRotation);
        post("屏幕旋转,重建画面…");
        Socket socket = activeSocket;
        if (socket != null) {
            pendingRotation = true;
            try {
                socket.close(); // 触发 streamLoop 走重建分支
            } catch (IOException ignored) {
                // 资源清理/可选能力探测，失败可安全忽略
            }
        } else {
            pendingRotation = true;
            backgroundRestart();
        }
    }

    private final DisplayManager.DisplayListener displayListener =
            new DisplayManager.DisplayListener() {
                @Override
                public void onDisplayAdded(int displayId) {
                }

                @Override
                public void onDisplayRemoved(int displayId) {
                }

                @Override
                public void onDisplayChanged(int displayId) {
                    if (displayId != android.view.Display.DEFAULT_DISPLAY) {
                        return;
                    }
                    mainHandler.removeCallbacks(rotationAction);
                    mainHandler.postDelayed(rotationAction, 500); // 防抖,等旋转动画结束
                }
            };

    private final Runnable rotationAction = this::checkRotationRestart;

    private void releaseAll() {
        detachDamageOverlay();
        stopAudio();
        glTeardownAll();
        if (listenerRegistered) {
            listenerRegistered = false;
            mainHandler.removeCallbacks(rotationPoll);
            mainHandler.removeCallbacks(rotationAction);
            try {
                ((DisplayManager) getSystemService(DISPLAY_SERVICE))
                        .unregisterDisplayListener(displayListener);
            } catch (Exception ignored) {
                // 资源清理/可选能力探测，失败可安全忽略
            }
        }
        if (virtualDisplay != null) {
            try {
                virtualDisplay.release();
            } catch (Exception ignored) {
                // 资源清理/可选能力探测，失败可安全忽略
            }
            virtualDisplay = null;
        }
        releaseEncoder();
        if (projection != null) {
            try {
                projection.stop();
            } catch (Exception ignored) {
                // 资源清理/可选能力探测，失败可安全忽略
            }
            projection = null;
        }
    }

    @Override
    public void onDestroy() {
        stopping = true;
        super.onDestroy();
    }

    private void createChannel() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "LinkCast 投屏",
                NotificationManager.IMPORTANCE_LOW);
        manager.createNotificationChannel(channel);
    }

    private Notification buildNotification(String text) {
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("LinkCast 投屏")
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .build();
    }

    /** 请求编码器尽快输出一个关键帧(丢帧后不等 2 秒的 I 帧间隔)。 */
    private void requestIdrFrame() {
        try {
            android.os.Bundle params = new android.os.Bundle();
            params.putInt("request-sync-frame", 0); // MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME
            encoder.setParameters(params);
        } catch (Exception ignored) {
            // 资源清理/可选能力探测，失败可安全忽略
        }
    }

    private void post(String message) {
        Log.i("LinkCast", message);
        Listener l = listener;
        if (l != null) {
            l.onStatus(message);
        }
    }
}
