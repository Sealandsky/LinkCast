package com.linktv.phone;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/** 设备发现应答解析的单元测试（纯 Java，无需设备）。 */
public class DiscoveryCodecTest {

    @Test
    public void validResponseIsParsed() {
        DiscoveryCodec.Device d = DiscoveryCodec.parseResponse("LINKCAST|192.168.31.57|28900|123456");
        assertNotNull(d);
        assertEquals("192.168.31.57", d.ip);
        assertEquals(28900, d.port);
        assertEquals(123456, d.pin);
    }

    @Test
    public void wrongPrefixIsRejected() {
        assertNull(DiscoveryCodec.parseResponse("OTHER|192.168.1.1|28900|123456"));
    }

    @Test
    public void malformedPayloadIsRejected() {
        assertNull(DiscoveryCodec.parseResponse(null));
        assertNull(DiscoveryCodec.parseResponse("LINKCAST|192.168.1.1|28900"));
        assertNull(DiscoveryCodec.parseResponse("LINKCAST|192.168.1.1|abc|123456"));
        assertNull(DiscoveryCodec.parseResponse("LINKCAST|192.168.1.1|28900|999"));
        assertNull(DiscoveryCodec.parseResponse("LINKCAST|192.168.1.1|99999|123456"));
    }
}
