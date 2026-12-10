package com.linktv.phone;

/** 设备发现应答的解析逻辑，纯 Java 便于单元测试。 */
public final class DiscoveryCodec {

    public static final String RESPONSE_PREFIX = "LINKCAST|";

    private DiscoveryCodec() {
    }

    public static final class Device {
        public final String ip;
        public final int port;
        public final int pin;

        public Device(String ip, int port, int pin) {
            this.ip = ip;
            this.port = port;
            this.pin = pin;
        }
    }

    /** 解析 "LINKCAST|&lt;IP&gt;|&lt;端口&gt;|&lt;配对码&gt;"，非法返回 null。 */
    public static Device parseResponse(String payload) {
        if (payload == null || !payload.startsWith(RESPONSE_PREFIX)) return null;
        String[] parts = payload.split("\\|");
        if (parts.length != 4) return null;
        try {
            int port = Integer.parseInt(parts[2]);
            int pin = Integer.parseInt(parts[3]);
            if (port <= 0 || port > 65535 || pin < 100000 || pin > 999999) return null;
            return new Device(parts[1], port, pin);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
