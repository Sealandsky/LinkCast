package com.linktv.tv;

import android.content.Context;
import android.net.wifi.WifiManager;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;

/**
 * UDP 设备发现服务，监听 28902。
 * 发送端在局域网广播 "LINKCAST_DISCOVER?"，本服务回 "LINKCAST|<IP>|<视频端口>|<配对码>"。
 * 这样发送端无需手填 IP，且配对码随应答返回用于 TCP 握手鉴权。
 */
public class DiscoveryServer extends Thread {

    public static final int PORT = 28902;
    static final String REQUEST = "LINKCAST_DISCOVER?";
    static final String RESPONSE_PREFIX = "LINKCAST|";

    private final Context context;
    private final String lanIp;
    private final int pin;
    private volatile boolean running = true;
    private DatagramSocket socket;
    private WifiManager.MulticastLock multicastLock;

    public DiscoveryServer(Context context, String lanIp, int pin) {
        this.context = context;
        this.lanIp = lanIp;
        this.pin = pin;
        setName("LinkCast-Discovery");
    }

    @Override
    public void run() {
        try {
            // WiFi 下接收广播需持有 MulticastLock，否则部分机型会丢弃广播包
            WifiManager wifi = (WifiManager) context.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                multicastLock = wifi.createMulticastLock("LinkCastDiscovery");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
            socket = new DatagramSocket(null);
            socket.setReuseAddress(true);
            socket.bind(new java.net.InetSocketAddress(PORT));
            byte[] buf = new byte[128];
            while (running) {
                DatagramPacket request = new DatagramPacket(buf, buf.length);
                try {
                    socket.receive(request);
                } catch (IOException e) {
                    if (running) LogUtil.i("发现服务接收异常: " + e.getMessage());
                    continue;
                }
                String msg = new String(request.getData(), request.getOffset(),
                        request.getLength(), StandardCharsets.UTF_8).trim();
                if (!REQUEST.equals(msg)) continue;
                String payload = RESPONSE_PREFIX + lanIp + "|" + StreamServer.PORT + "|" + pin;
                byte[] reply = payload.getBytes(StandardCharsets.UTF_8);
                DatagramPacket response = new DatagramPacket(reply, reply.length,
                        request.getAddress(), request.getPort());
                try {
                    socket.send(response);
                } catch (IOException e) {
                    LogUtil.i("发现服务应答失败: " + e.getMessage());
                }
            }
        } catch (SocketException e) {
            LogUtil.i("发现服务监听失败: " + e.getMessage());
        } finally {
            closeSocket();
            releaseLock();
        }
    }

    public void shutdown() {
        running = false;
        closeSocket();
        releaseLock();
    }

    private void closeSocket() {
        if (socket != null) {
            socket.close();
            socket = null;
        }
    }

    private void releaseLock() {
        if (multicastLock != null) {
            try {
                multicastLock.release();
            } catch (RuntimeException e) {
                // 锁未成功获取时释放会抛异常，无需处理
            }
            multicastLock = null;
        }
    }
}
