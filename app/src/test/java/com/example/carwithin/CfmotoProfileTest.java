package com.example.carwithin;

import org.junit.Test;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import static org.junit.Assert.*;

/**
 * BDD scenarios for the 春风 (CFMOTO) 5 寸 / 6.2 寸 port.
 * Given the iOS CfmotoProfile specifications, When Android builds the profiles and parses the
 * dashboard's media configuration, Then dimensions, frame rate, bitrate and aligning match iOS.
 */
public class CfmotoProfileTest {

    private static byte[] mediaBody(int width, int height, int fps, int encoder) {
        return ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .putShort((short) width).putShort((short) height)
                .putInt(fps).putInt(encoder).array();
    }

    @Test
    public void givenIosCfmotoProfiles_whenBuilt_thenMatchSpec() {
        StreamProfile five = StreamProfile.cfmoto5();
        assertEquals(800, five.width());
        assertEquals(386, five.height());
        assertEquals(25, five.fps());
        assertEquals(2_500_000, five.bitrate());
        assertEquals(StreamProfile.Transport.EASYCONN_TCP, five.transport());
        assertEquals(StreamProfile.Codec.H264, five.codec());
        assertTrue(five.isAvailable());

        StreamProfile six = StreamProfile.cfmoto62();
        assertEquals(1024, six.width());
        assertEquals(514, six.height()); // 150AURA canvas 515 -> H.264 even 514 (round DOWN)
        assertEquals(30, six.fps());
        assertEquals(4_500_000, six.bitrate());
        assertEquals(StreamProfile.Transport.EASYCONN_TCP, six.transport());
        assertEquals(31, six.avcLevel());

        // Profiles survive persistence.
        assertEquals(five, StreamProfile.decode(five.encode()));
        assertEquals(six, StreamProfile.decode(six.encode()));
    }

    @Test
    public void givenCfmotoDashboardMedia_whenParsed_thenAlignedSizeAndFps() throws Exception {
        // 5 寸: 800×386, dashboard reports 30 fps.
        EasyConnPxcConnection.CaptureConfig five = EasyConnPxcConnection.parseCaptureConfig(mediaBody(800, 386, 30, 2));
        assertEquals(800, five.width());
        assertEquals(386, five.height());
        assertEquals(30, five.fps());

        // 5 寸 with unspecified fps defaults to 25 (matches iOS 800×386 heuristic).
        EasyConnPxcConnection.CaptureConfig fiveZero = EasyConnPxcConnection.parseCaptureConfig(mediaBody(800, 386, 0, 0));
        assertEquals(25, fiveZero.fps());
        assertEquals(2, fiveZero.encoder());

        // 6.2 寸: 1024×515 canvas -> 514 encode height (round down, matches 150AURA encoder).
        EasyConnPxcConnection.CaptureConfig six = EasyConnPxcConnection.parseCaptureConfig(mediaBody(1024, 515, 30, 2));
        assertEquals(1024, six.width());
        assertEquals(514, six.height());
        assertEquals(30, six.fps());

        EasyConnPxcConnection.CaptureConfig sixZero = EasyConnPxcConnection.parseCaptureConfig(mediaBody(1024, 515, 0, 2));
        assertEquals(30, sixZero.fps());

        // Short config (4 bytes) accepted with default fps/encoder.
        byte[] shortBody = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                .putShort((short) 800).putShort((short) 386).array();
        EasyConnPxcConnection.CaptureConfig shortCfg = EasyConnPxcConnection.parseCaptureConfig(shortBody);
        assertEquals(800, shortCfg.width());
        assertEquals(386, shortCfg.height());
        assertEquals(25, shortCfg.fps());
        assertEquals(2, shortCfg.encoder());
    }

    @Test
    public void givenCfmotoMedia_whenReplyBuilt_thenEncodesEncoderAndSize() throws Exception {
        EasyConnPxcConnection.CaptureConfig cfg = EasyConnPxcConnection.parseCaptureConfig(mediaBody(1024, 515, 30, 2));
        byte[] reply = EasyConnPxcConnection.buildCaptureReply(cfg);
        assertEquals(9, reply.length);
        ByteBuffer rb = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(2, rb.getInt(0));
        assertEquals(1024, rb.getShort(4) & 0xFFFF);
        assertEquals(514, rb.getShort(6) & 0xFFFF);
    }

    @Test
    public void givenUnsafeCfmotoMedia_whenParsed_thenRejected() {
        for (byte[] invalid : new byte[][]{
                new byte[0],
                new byte[]{0, 4, 0},
                mediaBody(0, 480, 30, 2),
                mediaBody(65535, 480, 30, 2),
                mediaBody(800, 0, 30, 2)}) {
            try {
                EasyConnPxcConnection.parseCaptureConfig(invalid);
                fail("accepted invalid PXC media configuration length=" + invalid.length);
            } catch (IOException expected) {
                // expected
            }
        }
    }

    @Test
    public void givenHuNames_whenMatched_thenOnlyCfmotoAccepted() {
        assertTrue(DeviceCatalog.cfmotoCandidate("CFMOTO-1234"));
        assertTrue(DeviceCatalog.cfmotoCandidate("direct-go-CFMOTO-9999"));
        assertTrue(DeviceCatalog.cfmotoCandidate("cfmoto-abc"));
        assertFalse(DeviceCatalog.cfmotoCandidate("ZEEHO-ABC123"));
        assertFalse(DeviceCatalog.cfmotoCandidate("QJMotor-1234"));
        assertFalse(DeviceCatalog.cfmotoCandidate(null));
    }
}
