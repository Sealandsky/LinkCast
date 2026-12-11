package com.linktv.tv;

import android.util.Log;
import android.view.Surface;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * TCP 接收服务。
 *
 * 帧格式:4 字节大端长度 + H.264 Annex B access unit。
 * 同一时刻只保留一个客户端,新客户端接入时踢掉旧连接。
 */
public class StreamServer extends Thread {

    public static final int PORT = 28900;
    private static final int MAX_FRAME = 8 * 1024 * 1024;

    public interface Listener {
        void onStatus(String message);

        void onVideoSize(int width, int height, int cropTop);
    }

    private final Listener listener;
    private final Surface surface;
    private final int pin;
    private volatile boolean running = true;
    private volatile Socket client;
    private ServerSocket serverSocket;

    public StreamServer(Listener listener, Surface surface, int pin) {
        this.listener = listener;
        this.surface = surface;
        this.pin = pin;
        setName("LinkCast-Server");
    }

    @Override
    public void run() {
        // 双实例竞态自愈:旧实例还持有端口时(如配置重建),等待其释放而非直接失败
        ServerSocket bound = null;
        for (int attempt = 0; attempt < 15 && running; attempt++) {
            try {
                bound = new ServerSocket();
                bound.setReuseAddress(true);
                bound.bind(new java.net.InetSocketAddress(PORT));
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
                post("端口占用,等待释放(" + (attempt + 1) + "/15)…");
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
        if (bound == null) {
            post("监听 28900 端口失败");
            return;
        }
        serverSocket = bound;
        post("等待手机连接…");
        while (running) {
            Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (IOException e) {
                break;
            }
            if (!running) {
                closeQuietly(socket);
                break;
            }
            kickClient();
            client = socket;
            new Thread(() -> serve(socket), "LinkCast-Client").start();
        }
        kickClient();
    }

    private void serve(Socket socket) {
        post("已连接: " + socket.getInetAddress().getHostAddress());
        VideoDecoder decoder = null;
        try {
            DataInputStream in = new DataInputStream(
                    new BufferedInputStream(socket.getInputStream(), 128 * 1024));
            // 协议头 v1.4:"LTV3"+宽+高+顶部裁剪+u32 配对码;兼容 v1.2 LTV2 / v1.1 LTV1
            byte[] magic = new byte[4];
            in.readFully(magic);
            int width;
            int height;
            int cropTop;
            if (magic[0] == 'L' && magic[1] == 'T' && magic[2] == 'V' && magic[3] == '3') {
                width = in.readUnsignedShort();
                height = in.readUnsignedShort();
                cropTop = in.readUnsignedShort();
                int token = in.readInt();
                if (token != pin) {
                    post("配对码错误，已拒绝连接");
                    return;
                }
            } else if (magic[0] == 'L' && magic[1] == 'T' && magic[2] == 'V' && magic[3] == '2') {
                width = in.readUnsignedShort();
                height = in.readUnsignedShort();
                cropTop = in.readUnsignedShort();
            } else if (magic[0] == 'L' && magic[1] == 'T' && magic[2] == 'V'
                    && magic[3] == '1') {
                width = in.readUnsignedShort();
                height = in.readUnsignedShort();
                cropTop = 0;
            } else {
                throw new IOException("协议头不匹配");
            }
            post("来源 " + width + "x" + height + " 裁剪顶部 " + cropTop);
            // 立即按握手参数应用显示变换并隐藏状态卡——不等 MTK 迟到的格式事件
            listener.onVideoSize(width, height, cropTop);
            decoder = new VideoDecoder(surface, listener, width, height, cropTop);
            while (running) {
                int len = in.readInt();
                if (len <= 0 || len > MAX_FRAME) {
                    throw new IOException("非法帧长度: " + len);
                }
                byte[] accessUnit = new byte[len];
                in.readFully(accessUnit);
                decoder.feed(accessUnit);
            }
        } catch (IOException e) {
            if (running) {
                post("连接断开: " + e.getMessage());
            }
        } finally {
            if (decoder != null) {
                decoder.release();
            }
            closeQuietly(socket);
            if (client == socket) {
                client = null;
            }
            if (running) {
                post("等待手机连接…");
            }
        }
    }

    public void shutdown() {
        running = false;
        closeQuietly(client);
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
                // 资源清理路径，失败可安全忽略
            }
        }
    }

    private void kickClient() {
        Socket old = client;
        client = null;
        closeQuietly(old);
    }

    private void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // 资源清理路径，失败可安全忽略
            }
        }
    }

    private void post(String message) {
        Log.i("LinkCast", message);
        listener.onStatus(message);
    }
}
