package com.linktv.tv;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Enumeration;
import java.util.Locale;

/** 局域网 IP 选择与网卡过滤，纯 Java 逻辑便于单元测试。 */
public final class NetworkHelper {

    private NetworkHelper() {
    }

    /** 虚拟/非局域网网卡前缀：VPN、Docker、网桥等会给出不可达的 IP。 */
    private static final String[] VIRTUAL_PREFIXES = {
            "veth", "virbr", "docker", "br-", "tun", "ppp", "dummy", "sit", "lo"
    };

    public static boolean isVirtualInterface(String name) {
        if (name == null) return true;
        String n = name.toLowerCase(Locale.ROOT);
        for (String prefix : VIRTUAL_PREFIXES) {
            if (n.startsWith(prefix)) return true;
        }
        return false;
    }

    public static boolean isUsableIp(InetAddress addr) {
        if (!(addr instanceof Inet4Address)) return false;
        if (addr.isLoopbackAddress() || addr.isLinkLocalAddress()) return false;
        String ip = addr.getHostAddress();
        return ip != null && !ip.startsWith("169.254.");
    }

    /** 取第一个真实局域网 IPv4；跳过回环、link-local、VPN/虚拟网卡。 */
    public static String pickLanIp() {
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                if (isVirtualInterface(ni.getName())) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (isUsableIp(a)) return a.getHostAddress();
                }
            }
        } catch (SocketException e) {
            return "未获取到网络";
        }
        return "未获取到网络";
    }
}
