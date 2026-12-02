package com.example.carwithin;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * 春风 CFMOTO 仪表（MotoPlay / PXC）的线上格式，不依赖 Android，可在 JVM 单元测试。
 *
 * 与台铃/极核共用 16 字节控制头和 8 字节媒体头，但命令集、采集配置解析和
 * 逐帧交付方式不同：春风在 10920 上用 114 逐帧拉裸 H.264，帧前只有 4 字节长度，
 * 没有极核的 8 字节零前缀与 0x72 反馈。
 */
public final class CfmotoProtocol {
    private CfmotoProtocol() {}

    public static final int PORT_VIDEO = 10920;
    public static final int PORT_MEDIA = 10921;
    public static final int PORT_CONTROL = 10922;
    public static final int PORT_PROBE = 10930;

    public static final int CMD_CHANNEL_CONTROL = 0x10000;
    public static final int CMD_CHANNEL_DATA = 0x20000;
    public static final int CMD_CLIENT_INFO = 0x10010;
    public static final int CMD_QUERY_SPEED = 0x10690;
    public static final int CMD_CHECK_SN = 0x103e0;
    public static final int CMD_HEARTBEAT = 0x70000000;
    public static final int CMD_PROBE = 0x70000010;
    public static final int CMD_PROBE_ACK = 0x70000011;
    public static final int CMD_SN_RESULT = 0x201c0;
    public static final int CMD_MEDIA_FEATURE = 0x10020;
    public static final int CMD_OTA_FTP_INFO = 0x103a0;
    public static final int CMD_TIME_SYNC = 0x10600;
    public static final int CMD_QUERY_TIME = 0x10450;
    public static final int CMD_SOCK_SERVER_INFO = 0x104a0;
    public static final int CMD_LOG_REPORT = 0x10780;

    public static final int MEDIA_CONFIG_CAPTURE = 16;
    public static final int MEDIA_GET_VERSION = 48;
    public static final int MEDIA_HEARTBEAT = 64;
    public static final int MEDIA_CONFIG_EXTEND = 96;
    public static final int MEDIA_DATA_START = 112;
    public static final int MEDIA_DATA_NEXT = 114;

    public record Control(int command, int identifier, byte[] payload) {}

    /** 仪表配置的采集规格。尺寸已按偶数对齐（1024×515 → 1024×516），这是回给仪表、也是本机编码的尺寸。 */
    public record Capture(int width, int height, int fps, int encoder, int extension,
                          int requestedWidth, int requestedHeight, int reportedFps) {}

    public static byte[] control(int command, int identifier, byte[] payload) {
        int size = 16 + (payload == null ? 0 : payload.length);
        if (size > 65536) throw new IllegalArgumentException("春风控制帧过长");
        ByteBuffer b = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(command).putInt(size).putInt(command ^ size).putInt(identifier);
        if (payload != null && payload.length > 0) b.put(payload);
        return b.array();
    }

    public static Control readControl(InputStream in) throws IOException {
        ByteBuffer head = ByteBuffer.wrap(exact(in, 16)).order(ByteOrder.LITTLE_ENDIAN);
        int command = head.getInt(), size = head.getInt();
        int check = head.getInt(), identifier = head.getInt();
        if (size < 16 || size > 65536 || check != (command ^ size))
            throw new IOException("春风控制帧长度或异或校验错误，命令 0x" + Integer.toHexString(command));
        return new Control(command, identifier, exact(in, size - 16));
    }

    public static byte[] captureReply(Capture capture) {
        // 官方实现第 1 个 int 恒写 2（H.264 软/硬编码标识），不跟着仪表的字段回显。
        return ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(2).putShort((short) capture.width())
                .putShort((short) capture.height()).put((byte) capture.extension()).array();
    }

    public static Capture parseCapture(byte[] body) throws IOException {
        if (body == null || body.length < 4) throw new IOException("春风仪表媒体配置缺少完整尺寸");
        ByteBuffer b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
        int requestedWidth = b.getShort(0) & 65535, requestedHeight = b.getShort(2) & 65535;
        if (requestedWidth < 240 || requestedWidth > 1920 || requestedHeight < 240 || requestedHeight > 1080)
            throw new IOException("春风媒体尺寸超出安全范围：" + requestedWidth + "×" + requestedHeight);
        int reportedFps = body.length >= 8 ? b.getInt(4) : -1;
        int fps = reportedFps >= 1 && reportedFps <= 60 ? reportedFps
                : (requestedWidth == 800 && requestedHeight == 386 ? 25 : 30);
        int encoder = body.length >= 12 ? b.getInt(8) : 2;
        if (encoder == 0) encoder = 2;
        int extension = body.length >= 30 ? (body[29] & 255) : 0;
        int width = requestedWidth & ~1, height = (requestedHeight & 1) == 0 ? requestedHeight : requestedHeight + 1;
        return new Capture(width, height, fps, encoder, extension, requestedWidth, requestedHeight, reportedFps);
    }

    /** 逐帧交付：4 字节小端长度 + Annex-B 访问单元。三字节起始码补齐为四字节，与抓包一致。 */
    public static byte[] frame(byte[] accessUnit) throws IOException {
        if (accessUnit == null || accessUnit.length <= 4 || accessUnit.length > 8 * 1024 * 1024)
            throw new IOException("春风 H.264 帧为空或过长");
        byte[] unit = accessUnit;
        if (!(accessUnit[0] == 0 && accessUnit[1] == 0 && accessUnit[2] == 0 && accessUnit[3] == 1)) {
            if (!(accessUnit[0] == 0 && accessUnit[1] == 0 && accessUnit[2] == 1))
                throw new IOException("春风 H.264 帧不是 Annex-B 起始码");
            unit = new byte[accessUnit.length + 1];
            unit[3] = 1;
            System.arraycopy(accessUnit, 3, unit, 4, accessUnit.length - 3);
        }
        return ByteBuffer.allocate(4 + unit.length).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(unit.length).put(unit).array();
    }

    public static byte[] versionReply() {
        return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(3).putInt(1).array();
    }

    public static byte[] captureExtendReply() {
        return "{\"state\":0}".getBytes(StandardCharsets.UTF_8);
    }

    /** 春风仪表热点固定把仪表放在网关（.1）；用户也可以手填实际地址。 */
    public static String gateway(String localIp) {
        if (localIp == null) return null;
        String[] parts = localIp.trim().split("\\.");
        if (parts.length != 4) return null;
        for (String part : parts) {
            try {
                int value = Integer.parseInt(part);
                if (value < 0 || value > 255) return null;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return parts[0] + "." + parts[1] + "." + parts[2] + ".1";
    }

    public static boolean validIpv4(String text) {
        if (text == null) return false;
        String value = text.trim();
        if (!value.matches("(?:\\d{1,3}\\.){3}\\d{1,3}")) return false;
        for (String part : value.split("\\.")) {
            try {
                if (Integer.parseInt(part) > 255) return false;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return true;
    }

    static byte[] exact(InputStream in, int size) throws IOException {
        byte[] bytes = new byte[size];
        int offset = 0;
        while (offset < size) {
            int n = in.read(bytes, offset, size - offset);
            if (n < 0) throw new EOFException("春风连接已关闭");
            offset += n;
        }
        return bytes;
    }
}
