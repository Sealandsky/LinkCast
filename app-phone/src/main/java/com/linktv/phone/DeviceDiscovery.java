package com.linktv.phone;

import android.content.Context;
import android.net.wifi.WifiManager;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * UDP 设备发现：向局域网广播探测包，收集接收端应答。
 * 返回列表的每项为 {IP, 视频端口, 配对码}，发送端据此填 IP 并在握手时带配对码。
 */
public final class DeviceDiscovery {

    public static final int PORT = 28902;
    private static final String REQUEST = "LINKCAST_DISCOVER?";

    /** 广播探测并等待 timeoutMs 毫秒，去重后返回发现的设备。 */
    public static List<DiscoveryCodec.Device> scan(Context context, int timeoutMs) {
        List<DiscoveryCodec.Device> devices = new ArrayList<>();
        DatagramSocket socket = null;
        WifiManager.MulticastLock lock = null;
        try {
            WifiManager wifi = (WifiManager) context.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                lock = wifi.createMulticastLock("LinkCastDiscovery");
                lock.setReferenceCounted(false);
                lock.acquire();
            }
            socket = new DatagramSocket();
            socket.setBroadcast(true);
            socket.setSoTimeout(timeoutMs);
            byte[] req = REQUEST.getBytes(StandardCharsets.UTF_8);
            DatagramPacket packet = new DatagramPacket(req, req.length,
                    InetAddress.getByName("255.255.255.255"), PORT);
            socket.send(packet);

            long deadline = System.currentTimeMillis() + timeoutMs;
            byte[] buf = new byte[128];
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket reply = new DatagramPacket(buf, buf.length);
                try {
                    socket.receive(reply);
                } catch (IOException e) {
                    break; // 超时，收集结束
                }
                String msg = new String(reply.getData(), reply.getOffset(),
                        reply.getLength(), StandardCharsets.UTF_8).trim();
                DiscoveryCodec.Device device = DiscoveryCodec.parseResponse(msg);
                if (device != null) {
                    boolean dup = false;
                    for (DiscoveryCodec.Device d : devices) {
                        if (d.ip.equals(device.ip)) {
                            dup = true;
                            break;
                        }
                    }
                    if (!dup) devices.add(device);
                }
            }
        } catch (IOException e) {
            // 广播不可用（如未连 WiFi）时返回空列表，由 UI 提示手填 IP
        } finally {
            if (socket != null) socket.close();
            if (lock != null) {
                try {
                    lock.release();
                } catch (RuntimeException ignored) {
                    // 锁未成功获取时释放会抛异常，无需处理
                }
            }
        }
        return devices;
    }
}
