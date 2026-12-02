package com.example.carwithin;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.Assert.*;

/** 春风 6.2 寸媒体协商、逐帧封装与 StreamProfile 预设。采集值对齐 iOS CfmotoNegotiationSmoke。 */
public class CfmotoProtocolTest {
    @Test public void sixInchConfigIsAlignedToEvenHeight() throws Exception {
        // 仪表要求 1024×515@30，H.264 4:2:0 需要偶数 → 1024×516
        ByteBuffer body = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .putShort((short) 1024).putShort((short) 515).putInt(30).putInt(2);
        CfmotoProtocol.Capture capture = CfmotoProtocol.parseCapture(body.array());
        assertEquals(1024, capture.requestedWidth());
        assertEquals(515, capture.requestedHeight());
        assertEquals(1024, capture.width());
        assertEquals(516, capture.height());
        assertEquals(30, capture.fps());
        assertEquals(2, capture.encoder());
        assertEquals(30, capture.reportedFps());
    }

    @Test public void fiveInchConfigWithoutFpsFallsBackToTwentyFive() throws Exception {
        byte[] body = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                .putShort((short) 800).putShort((short) 386).array();
        CfmotoProtocol.Capture capture = CfmotoProtocol.parseCapture(body);
        assertEquals(800, capture.width());
        assertEquals(386, capture.height());
        assertEquals(25, capture.fps());
        assertEquals(-1, capture.reportedFps());
        assertEquals(2, capture.encoder());
    }

    @Test public void captureReplyKeepsEncoderAndNegotiatedSize() throws Exception {
        byte[] body = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .putShort((short) 1024).putShort((short) 515).putInt(30).putInt(2).array();
        byte[] reply = CfmotoProtocol.captureReply(CfmotoProtocol.parseCapture(body));
        assertEquals(9, reply.length);
        ByteBuffer read = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(2, read.getInt());
        assertEquals(1024, read.getShort() & 65535);
        assertEquals(516, read.getShort() & 65535);
        assertEquals(0, read.get() & 255);
    }

    @Test(expected = java.io.IOException.class) public void unsafeMediaSizeIsRejected() throws Exception {
        CfmotoProtocol.parseCapture(new byte[]{0x10, 0x27, 0x01, 0x00});
    }

    @Test public void threeByteStartCodeIsNormalisedToFourBytes() throws Exception {
        byte[] accessUnit = {0, 0, 1, 0x65, 0x11, 0x22};
        byte[] packet = CfmotoProtocol.frame(accessUnit);
        assertEquals(4 + accessUnit.length + 1, packet.length);
        assertEquals(accessUnit.length + 1, ByteBuffer.wrap(packet, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt());
        assertArrayEquals(new byte[]{0, 0, 0, 1, 0x65, 0x11, 0x22}, Arrays.copyOfRange(packet, 4, packet.length));
    }

    @Test public void frameCarriesLittleEndianLengthAndAnnexBPayload() throws Exception {
        byte[] accessUnit = {0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1e};
        byte[] packet = CfmotoProtocol.frame(accessUnit);
        assertEquals(4 + accessUnit.length, packet.length);
        assertEquals(accessUnit.length, ByteBuffer.wrap(packet, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt());
        assertArrayEquals(accessUnit, Arrays.copyOfRange(packet, 4, packet.length));
    }

    @Test(expected = java.io.IOException.class) public void nonAnnexBFrameIsRejected() throws Exception {
        CfmotoProtocol.frame(new byte[]{0, 0, 1, 0x67});
    }

    @Test public void controlFrameRoundTripsWithIdentifierAndXorCheck() throws Exception {
        byte[] payload = "hello".getBytes(StandardCharsets.UTF_8);
        byte[] packet = CfmotoProtocol.control(0x10010, 7, payload);
        ByteBuffer head = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(0x10010, head.getInt());
        int size = head.getInt();
        assertEquals(16 + payload.length, size);
        assertEquals(0x10010 ^ size, head.getInt());
        assertEquals(7, head.getInt());
        CfmotoProtocol.Control read = CfmotoProtocol.readControl(new ByteArrayInputStream(packet));
        assertEquals(0x10010, read.command());
        assertEquals(7, read.identifier());
        assertArrayEquals(payload, read.payload());
    }

    @Test(expected = java.io.IOException.class) public void controlFrameWithBrokenXorIsRejected() throws Exception {
        byte[] packet = CfmotoProtocol.control(0x10000, 0, new byte[0]);
        packet[8] ^= 0x40;
        CfmotoProtocol.readControl(new ByteArrayInputStream(packet));
    }

    @Test public void gatewayComesFromLocalAddressLastOctet() {
        assertEquals("192.168.137.1", CfmotoProtocol.gateway("192.168.137.23"));
        assertEquals("10.0.0.1", CfmotoProtocol.gateway("10.0.0.9"));
        assertNull(CfmotoProtocol.gateway("not-an-ip"));
    }

    @Test public void instrumentAddressValidation() {
        assertTrue(CfmotoProtocol.validIpv4("192.168.137.1"));
        assertFalse(CfmotoProtocol.validIpv4("192.168.137.256"));
        assertFalse(CfmotoProtocol.validIpv4("192.168.137"));
        assertFalse(CfmotoProtocol.validIpv4(""));
    }

    @Test public void cfmotoPresetsSurviveEncodeRoundTrip() {
        StreamProfile five = StreamProfile.cfmoto5();
        StreamProfile six = StreamProfile.cfmoto62();
        assertEquals(StreamProfile.Transport.CFMOTO_TCP, five.transport());
        assertEquals(StreamProfile.Transport.CFMOTO_TCP, six.transport());
        assertEquals(five, StreamProfile.decode(five.encode()));
        assertEquals(six, StreamProfile.decode(six.encode()));
        assertEquals(new StreamProfile(800, 386, 25, 2500000, 0, StreamProfile.Scale.CROP,
                StreamProfile.Codec.H264, 80, StreamProfile.Transport.CFMOTO_TCP), five);
        assertEquals(new StreamProfile(1024, 516, 30, 4500000, 0, StreamProfile.Scale.CROP,
                StreamProfile.Codec.H264, 80, StreamProfile.Transport.CFMOTO_TCP), six);
        assertTrue(five.label().contains("春风 5 寸"));
        assertTrue(six.label().contains("春风 6.2 寸"));
        assertEquals(31, six.avcLevel());
    }

    @Test public void oldTransportOrdinalsStayStable() {
        assertEquals(0, StreamProfile.Transport.DIRECT.ordinal());
        assertEquals(1, StreamProfile.Transport.KCP.ordinal());
        assertEquals(2, StreamProfile.Transport.TAILING_TCP.ordinal());
        assertEquals(3, StreamProfile.Transport.ZEEHO_TCP.ordinal());
        assertEquals(4, StreamProfile.Transport.CFMOTO_TCP.ordinal());
        assertEquals(StreamProfile.Transport.TAILING_TCP, StreamProfile.tailing43().transport());
        assertEquals(StreamProfile.Transport.ZEEHO_TCP, StreamProfile.zeeho62().transport());
    }
}
