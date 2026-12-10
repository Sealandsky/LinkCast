package com.linktv.tv;

import org.junit.Test;

import java.net.InetAddress;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 网卡过滤与 IP 合法性判断的单元测试（纯 Java，无需设备）。 */
public class NetworkHelperTest {

    @Test
    public void virtualInterfacesAreRejected() throws Exception {
        String[] virtual = {"veth-abc", "virbr0", "docker0", "br-1234", "tun0", "ppp0", "dummy0", "sit0", "lo"};
        for (String name : virtual) {
            assertTrue(name + " 应判定为虚拟网卡", NetworkHelper.isVirtualInterface(name));
        }
    }

    @Test
    public void realWlanInterfacesAreAccepted() throws Exception {
        String[] real = {"wlan0", "eth0", "wlan1", "en0"};
        for (String name : real) {
            assertFalse(name + " 应判定为真实网卡", NetworkHelper.isVirtualInterface(name));
        }
    }

    @Test
    public void loopbackAndLinkLocalAreRejected() throws Exception {
        assertFalse(NetworkHelper.isUsableIp(InetAddress.getByName("127.0.0.1")));
        assertFalse(NetworkHelper.isUsableIp(InetAddress.getByName("169.254.1.2")));
    }

    @Test
    public void privateLanIpIsAccepted() throws Exception {
        assertTrue(NetworkHelper.isUsableIp(InetAddress.getByName("192.168.31.57")));
        assertTrue(NetworkHelper.isUsableIp(InetAddress.getByName("10.0.0.5")));
    }
}
