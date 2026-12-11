package com.linktv.tv;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;

/**
 * 音频接收服务:28901 端口。
 * 协议:连接后为 "LTA1" + u16 采样率 + u16 声道数(大端),
 * 随后每帧为 u16 长度 + 内容;首帧固定为 AAC AudioSpecificConfig(csd-0),
 * 其余为 AAC 裸帧。
 */
public class AudioServer extends Thread {

    private ServerSocket serverSocket;
    private final int pin;
    private volatile boolean running = true;

    public AudioServer(int pin) {
        this.pin = pin;
        setName("LinkCast-AudioSrv");
    }

    @Override
    public void run() {
        ServerSocket bound = null;
        for (int attempt = 0; attempt < 15 && running; attempt++) {
            try {
                bound = new ServerSocket();
                bound.setReuseAddress(true);
                bound.bind(new java.net.InetSocketAddress(28901));
                break;
            } catch (IOException e) {
                if (bound != null) {
                    try {
                        bound.close();
                    } catch (IOException ignored) {
                        // 资源清理路径，失败可安全忽略
                    }
                    bound = null;
                }
                LogUtil.i("音频端口占用,等待释放(" + (attempt + 1) + "/15)…");
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
        if (bound == null) {
            LogUtil.i("音频服务监听失败");
            return;
        }
        serverSocket = bound;
        LogUtil.i("音频服务就绪 28901");
        while (running) {
            Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (IOException e) {
                break;
            }
            if (!running) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // 资源清理路径，失败可安全忽略
                }
                break;
            }
            new Thread(() -> serve(socket), "LinkCast-Audio").start();
        }
    }

    private void serve(Socket socket) {
        MediaCodec decoder = null;
        AudioTrack track = null;
        try {
            socket.setTcpNoDelay(true);
            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            byte[] magic = new byte[4];
            in.readFully(magic);
            if (magic[0] != 'L' || magic[1] != 'T' || magic[2] != 'A'
                    || (magic[3] != '1' && magic[3] != '2')) {
                throw new IOException("音频协议头不匹配");
            }
            int sampleRate = in.readUnsignedShort();
            int channels = in.readUnsignedShort();
            if (magic[3] == '2') {
                // LTA2 在头部末尾多带 u32 配对码
                int token = in.readInt();
                if (token != pin) {
                    LogUtil.i("音频配对码错误，已拒绝连接");
                    return;
                }
            }
            int csdLen = in.readUnsignedShort();
            byte[] csd = new byte[csdLen];
            in.readFully(csd);
            LogUtil.i("音频会话 " + sampleRate + "Hz x" + channels);

            MediaFormat format = MediaFormat.createAudioFormat("audio/mp4a-latm", sampleRate, channels);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            format.setByteBuffer("csd-0", ByteBuffer.wrap(csd));
            decoder = MediaCodec.createDecoderByType("audio/mp4a-latm");
            decoder.configure(format, null, null, 0);
            decoder.start();

            int minBuf = AudioTrack.getMinBufferSize(sampleRate,
                    AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            AudioTrack.Builder builder = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    // 小缓冲压低延迟(~42ms);解码循环阻塞写会自然节流
                    .setBufferSizeInBytes(Math.max(minBuf, 8192));
            // PERFORMANCE_MODE_LOW_LATENCY 自 API 26 才有。低版本上直接调用会抛
            // NoSuchMethodError(属于 Error,catch (Exception) 抓不住),音频线程会静默死掉、
            // 只剩视频可用;因此按 SDK 版本保护,低版本退化为默认性能模式(延迟略高但可用)。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
            }
            track = builder.build();
            track.play();
            LogUtil.i("音频播放开始");

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long ptsUs = 0;
            long framesPerUs = 1024_000_000L / sampleRate; // AAC 每帧 1024 采样
            while (running) {
                int len = in.readUnsignedShort();
                if (len <= 0 || len > 8192) {
                    throw new IOException("非法音频帧长度 " + len);
                }
                byte[] frame = new byte[len];
                in.readFully(frame);
                int inIdx = decoder.dequeueInputBuffer(50_000);
                if (inIdx >= 0) {
                    ByteBuffer bb = decoder.getInputBuffer(inIdx);
                    bb.clear();
                    bb.put(frame);
                    decoder.queueInputBuffer(inIdx, 0, len, ptsUs, 0);
                    ptsUs += framesPerUs;
                }
                long deadline = System.currentTimeMillis() + 200;
                while (running && System.currentTimeMillis() < deadline) {
                    int outIdx = decoder.dequeueOutputBuffer(info, 10_000);
                    if (outIdx >= 0) {
                        ByteBuffer pcm = decoder.getOutputBuffer(outIdx);
                        if (pcm != null && info.size > 0) {
                            byte[] data = new byte[info.size];
                            pcm.position(info.offset);
                            pcm.get(data);
                            track.write(data, 0, data.length);
                        }
                        decoder.releaseOutputBuffer(outIdx, false);
                        if (info.flags != 0) {
                            break;
                        }
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        // 采样率/声道以输出为准,AudioTrack 已按协商值创建,忽略
                    } else {
                        break;
                    }
                }
            }
        } catch (Exception e) {
            LogUtil.i("音频会话结束: " + e.getMessage());
        } finally {
            if (track != null) {
                try {
                    track.stop();
                } catch (Exception ignored) {
                    // 资源清理路径，失败可安全忽略
                }
                track.release();
            }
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
            }
            try {
                socket.close();
            } catch (IOException ignored) {
                // 资源清理路径，失败可安全忽略
            }
            LogUtil.i("音频会话关闭");
        }
    }

    public void shutdown() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
                // 资源清理路径，失败可安全忽略
            }
        }
    }
}
