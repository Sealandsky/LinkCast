package com.linktv.tv;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;

/**
 * H.264 硬解渲染。
 *
 * 收到首个 SPS+PPS 后按需创建解码器;输入帧队列有上限,
 * 积压时丢弃最旧的帧以保住延迟。
 */
public class VideoDecoder {

    private static final String MIME = MediaFormat.MIMETYPE_VIDEO_AVC;
    /** 低延迟优先:积压上限收紧,溢出丢帧并用关键帧恢复,绝不带病多帧延迟显示。 */
    private static final int MAX_QUEUED = 8;
    /** 所有会话共用:解码器创建/释放串行化,防止快速重连时新旧解码器争抢 Surface。 */
    private static final Object CODEC_LOCK = new Object();

    private final Surface surface;
    private final StreamServer.Listener listener;
    private final int declaredWidth;
    private final int declaredHeight;
    private final int cropTop;
    private final ArrayDeque<byte[]> queue = new ArrayDeque<>();

    private MediaCodec decoder;
    private Thread decodeThread;
    private byte[] sps; // 含起始码
    private byte[] pps; // 含起始码
    private volatile boolean running = true;
    private boolean skipUntilKeyframe = false;
    private long frameIndex = 0;
    private volatile long renderedFrames = 0;
    private long lastFpsMark = 0;

    public VideoDecoder(Surface surface, StreamServer.Listener listener,
                        int declaredWidth, int declaredHeight, int cropTop) {
        this.surface = surface;
        this.listener = listener;
        // MTK 等解码器要求 configure 的分辨率与 SPS 一致,由发送端握手头提供
        this.declaredWidth = declaredWidth > 0 ? declaredWidth : 1920;
        this.declaredHeight = declaredHeight > 0 ? declaredHeight : 1080;
        this.cropTop = Math.max(0, cropTop);
    }

    /** 送入一个完整的 H.264 Annex B access unit。 */
    public void feed(byte[] accessUnit) {
        if (!running) {
            return;
        }
        synchronized (this) {
            if (decoder == null) {
                collectConfig(accessUnit);
                if (sps == null || pps == null) {
                    return; // 参数集未齐,先不解码
                }
                if (!startDecoder()) {
                    return;
                }
                // MTK 解码器管线要数帧才吐画面:首个 AU 复读三次,确保立即出图
                queue.add(accessUnit);
                queue.add(accessUnit);
                queue.add(accessUnit);
                notifyAll();
                return;
            }
            // 积压恢复:丢帧会打断 P 帧参考链,跳到下一个关键帧再恢复解码
            if (skipUntilKeyframe) {
                if (!hasIdr(accessUnit)) {
                    return;
                }
                skipUntilKeyframe = false;
            }
            queue.add(accessUnit);
            while (queue.size() > MAX_QUEUED) {
                queue.clear();
                if (hasIdr(accessUnit)) {
                    queue.add(accessUnit); // 关键帧自成起点,可直接重启解码
                } else {
                    skipUntilKeyframe = true;
                }
            }
            notifyAll();
        }
    }

    /** 判断 AU 是否含 IDR 帧(NAL type 5),用于积压丢帧后的安全恢复点检测。 */
    private static boolean hasIdr(byte[] au) {
        int n = au.length;
        int i = 0;
        while (i < n) {
            int sc = startCodeLengthAt(au, i);
            if (sc == 0) {
                i++;
                continue;
            }
            int nalStart = i + sc;
            if (nalStart < n && (au[nalStart] & 0x1F) == 5) {
                return true;
            }
            i = findStartCode(au, nalStart);
        }
        return false;
    }

    private boolean startDecoder() {
        try {
            synchronized (CODEC_LOCK) {
                MediaFormat format =
                        MediaFormat.createVideoFormat(MIME, declaredWidth, declaredHeight);
                format.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
                format.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
                decoder = MediaCodec.createDecoderByType(MIME);
                decoder.configure(format, surface, null, 0);
                decoder.start();
            }
            decodeThread = new Thread(this::decodeLoop, "LinkCast-Decode");
            decodeThread.start();
            post("解码器已启动");
            return true;
        } catch (Exception e) {
            android.util.Log.e("LinkCast", "decoder start failed", e);
            post("解码器创建失败: " + e);
            running = false;
            return false;
        }
    }

    private void decodeLoop() {
        MediaCodec codec = decoder;
        while (running && codec != null) {
            byte[] accessUnit;
            synchronized (this) {
                while (running && queue.isEmpty()) {
                    try {
                        wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                if (!running) {
                    break;
                }
                accessUnit = queue.pollFirst();
            }
            try {
                int index = codec.dequeueInputBuffer(10_000);
                if (index >= 0) {
                    ByteBuffer buffer = codec.getInputBuffer(index);
                    if (buffer != null) {
                        buffer.clear();
                        buffer.put(accessUnit);
                        codec.queueInputBuffer(index, 0, accessUnit.length,
                                frameIndex * 33_333L, 0);
                        frameIndex++;
                    }
                }
                drainOutput(codec);
            } catch (Exception e) {
                post("解码异常: " + e.getMessage());
                running = false;
            }
        }
    }

    private void drainOutput(MediaCodec codec) {
        while (running) {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int index = codec.dequeueOutputBuffer(info, 0);
            if (index >= 0) {
                codec.releaseOutputBuffer(index, true);
                renderedFrames++;
                if (renderedFrames % 150 == 0) {
                    long now = android.os.SystemClock.elapsedRealtime();
                    long fps = lastFpsMark > 0 ? 150_000L / (now - lastFpsMark) : 0;
                    lastFpsMark = now;
                    android.util.Log.i("LinkCast", "解码速率 " + fps + "fps");
                }
            } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat out = codec.getOutputFormat();
                int w = out.getInteger(MediaFormat.KEY_WIDTH);
                int h = out.getInteger(MediaFormat.KEY_HEIGHT);
                post("视频 " + w + "x" + h + " 裁剪 " + cropTop);
                listener.onVideoSize(w, h, cropTop);
            } else {
                break;
            }
        }
    }

    public void release() {
        running = false;
        synchronized (this) {
            notifyAll();
        }
        if (decodeThread != null) {
            try {
                decodeThread.join(1000);
            } catch (InterruptedException ignored) {
                // 资源清理路径，失败可安全忽略
            }
        }
        synchronized (CODEC_LOCK) {
            if (decoder != null) {
                try {
                    decoder.stop();
                } catch (Exception ignored) {
                    // 资源清理路径，失败可安全忽略
                }
                try {
                    decoder.release();
                } catch (Exception ignored) {
                    // 资源清理路径，失败可安全忽略
                }
                decoder = null;
            }
        }
    }

    private void post(String message) {
        android.util.Log.i("LinkCast", message);
        listener.onStatus(message);
    }

    /** 从 access unit 中扫描 SPS(7)/PPS(8),连同起始码一起保存。 */
    private void collectConfig(byte[] au) {
        int n = au.length;
        int i = 0;
        while (i < n) {
            int sc = startCodeLengthAt(au, i);
            if (sc == 0) {
                i++;
                continue;
            }
            int nalStart = i + sc;
            if (nalStart >= n) {
                break;
            }
            int type = au[nalStart] & 0x1F;
            int next = findStartCode(au, nalStart);
            if (type == 7 && sps == null) {
                sps = slice(au, i, next);
            } else if (type == 8 && pps == null) {
                pps = slice(au, i, next);
            }
            if (sps != null && pps != null) {
                return;
            }
            i = next;
        }
    }

    /** 返回 offset 处起始码长度(3 或 4),不是起始码返回 0。 */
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

    /** 找 from 之后第一个起始码的位置,找不到返回 data.length。 */
    private static int findStartCode(byte[] data, int from) {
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
}
