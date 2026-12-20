package com.localcast.pro.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;

public class ConnectionManagerTest {

    @Test
    public void acceptsTerminatedHandshake() throws IOException {
        BufferedReader reader = new BufferedReader(new StringReader("{\"command\":\"CONNECT_REQUEST\"}\r\n"));
        assertEquals("{\"command\":\"CONNECT_REQUEST\"}", ConnectionManager.readLimitedLine(reader));
    }

    @Test(expected = IOException.class)
    public void rejectsOversizedHandshake() throws IOException {
        BufferedReader reader = new BufferedReader(new StringReader("x".repeat(16 * 1024 + 1) + "\n"));
        ConnectionManager.readLimitedLine(reader);
    }

    @Test(expected = IOException.class)
    public void rejectsUnterminatedHandshake() throws IOException {
        BufferedReader reader = new BufferedReader(new StringReader("{\"command\":\"CONNECT_REQUEST\"}"));
        ConnectionManager.readLimitedLine(reader);
    }

    @Test
    public void rawStreamHandshakePreservesTrailingBinaryBytesAndUtf8() throws IOException {
        byte[] jsonBytes = "{\"deviceName\":\"客厅电视\"}\r\n".getBytes(StandardCharsets.UTF_8);
        byte[] trailingFrameHeader = new byte[]{0x03, 0x00, 0x00, 0x01};
        byte[] combined = new byte[jsonBytes.length + trailingFrameHeader.length];
        System.arraycopy(jsonBytes, 0, combined, 0, jsonBytes.length);
        System.arraycopy(trailingFrameHeader, 0, combined, jsonBytes.length, trailingFrameHeader.length);

        InputStream in = new ByteArrayInputStream(combined);
        assertEquals("{\"deviceName\":\"客厅电视\"}", ConnectionManager.readLimitedLine(in));

        byte[] remaining = new byte[trailingFrameHeader.length];
        assertEquals(trailingFrameHeader.length, in.read(remaining));
        assertArrayEquals(trailingFrameHeader, remaining);
    }

    @Test
    public void negotiatesPortraitPhoneToLandscapeTvPreservingAspectRatio() {
        // 竖屏手机 1080x2400 投 1920x1080 电视：方向无关匹配长边 1920，得 864x1920（不再压成 480x1080）
        int[] size = ConnectionManager.calculateNegotiatedSize(1080, 2400, 1920, 1080, "auto");
        assertEquals(864, size[0]);
        assertEquals(1920, size[1]);

        // 若接收端硬件解码器上限仅 1920x1080，则自动贴合 480x1080 保护硬解兼容
        int[] capped = ConnectionManager.calculateNegotiatedSize(
                1080, 2400, 1920, 1080, "auto", 1920, 1080, 0, 60);
        assertEquals(480, capped[0]);
        assertEquals(1080, capped[1]);
    }

    @Test
    public void negotiatesLandscapeTabletWithinResolutionPreference() {
        // 2560x1600 平板投 4K 电视，偏好限制 720p（长边 1280，短边 720）
        int[] size = ConnectionManager.calculateNegotiatedSize(2560, 1600, 3840, 2160, "720p");
        assertEquals(1152, size[0]);
        assertEquals(720, size[1]);
    }

    @Test
    public void alignsLandscapeTabletPhysicalModeToCurrentRotation() {
        int[] aligned = com.localcast.pro.utils.DisplayUtils
                .alignOrientation(1840, 2880, 2880, 1840);
        assertEquals(2880, aligned[0]);
        assertEquals(1840, aligned[1]);

        // auto 模式下匹配 1080p 电视纵深 1680x1080，稳跑单 Slice 快速解码通路
        int[] autoSize = ConnectionManager.calculateNegotiatedSize(
                aligned[0], aligned[1], 1920, 1080, "auto", 3840, 2160, 972_000, 60);
        assertEquals(1680, autoSize[0]);
        assertEquals(1080, autoSize[1]);

        // native 模式下在允许的帧率/解码上限内保留原生 2880x1840
        int[] nativeSize = ConnectionManager.calculateNegotiatedSize(
                aligned[0], aligned[1], 1920, 1080, "native", 3840, 2160, 972_000, 30);
        assertEquals(2880, nativeSize[0]);
        assertEquals(1840, nativeSize[1]);
    }

    @Test
    public void resolvesBitratePreferenceCorrectly() {
        assertEquals(7_500_000, ConnectionManager.resolveBitratePreference("auto", 7_500_000));
        assertEquals(1_500_000, ConnectionManager.resolveBitratePreference("low", 7_500_000));
        assertEquals(10_000_000, ConnectionManager.resolveBitratePreference("high", 7_500_000));
        assertEquals(20_000_000, ConnectionManager.resolveBitratePreference("extreme", 7_500_000));
    }

    @Test
    public void selectsValidAvcLevelForHighFrameRateResolutions() {
        assertEquals(android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel31,
                com.localcast.pro.utils.CodecUtils.selectAvcLevel(1280, 720, 30));
        assertEquals(android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel41,
                com.localcast.pro.utils.CodecUtils.selectAvcLevel(1680, 1080, 30));
        assertEquals(android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel42,
                com.localcast.pro.utils.CodecUtils.selectAvcLevel(1680, 1080, 60));
        assertEquals(android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel42,
                com.localcast.pro.utils.CodecUtils.selectAvcLevel(1920, 1080, 60));
        assertEquals(android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel51,
                com.localcast.pro.utils.CodecUtils.selectAvcLevel(3840, 2160, 30));
        assertEquals(android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel52,
                com.localcast.pro.utils.CodecUtils.selectAvcLevel(3840, 2160, 60));
    }

    @Test
    public void negotiatesHevcWhenBothPeersSupportProtocolV2AndHardware() {
        assertEquals("hevc", ConnectionManager.resolveNegotiatedCodec(
                ConnectionManager.PROTOCOL_VERSION, "hevc,avc", "auto", "auto", true));
        assertEquals("hevc", ConnectionManager.resolveNegotiatedCodec(
                ConnectionManager.PROTOCOL_VERSION, "hevc,avc", "hevc", "auto", true));
    }

    @Test
    public void fallsBackToAvcForLegacyProtocolOrEitherSideConstraint() {
        // 旧版协议 v1 发送端没有双向降级同步，必须保守回落 AVC
        assertEquals("avc", ConnectionManager.resolveNegotiatedCodec(
                1, "hevc,avc", "auto", "auto", true));
        // 发送端或接收端任一端锁定 avc
        assertEquals("avc", ConnectionManager.resolveNegotiatedCodec(
                2, "hevc,avc", "avc", "auto", true));
        assertEquals("avc", ConnectionManager.resolveNegotiatedCodec(
                2, "hevc,avc", "auto", "avc", true));
        // 发送端或接收端硬件不支持 HEVC
        assertEquals("avc", ConnectionManager.resolveNegotiatedCodec(
                2, "avc", "auto", "auto", true));
        assertEquals("avc", ConnectionManager.resolveNegotiatedCodec(
                2, "hevc,avc", "auto", "auto", false));
    }

    @Test
    public void calculatesDistinctHevcAvcBitratesAndFiltersSecureCodecs() {
        int avc1080p60 = com.localcast.pro.utils.CodecUtils.calculateRecommendedBitrate(
                1920, 1080, 60, com.localcast.pro.utils.CodecUtils.MIME_AVC);
        int hevc1080p60 = com.localcast.pro.utils.CodecUtils.calculateRecommendedBitrate(
                1920, 1080, 60, com.localcast.pro.utils.CodecUtils.MIME_HEVC);
        assertTrue(hevc1080p60 < avc1080p60);
        assertTrue(avc1080p60 <= 9_000_000);

        assertTrue(com.localcast.pro.utils.CodecUtils.isSecureCodecName("OMX.amlogic.hevc.decoder.awesome.secure"));
        assertTrue(com.localcast.pro.utils.CodecUtils.isSecureCodecName("c2.qti.hevc.decoder.secure"));
        assertFalse(com.localcast.pro.utils.CodecUtils.isSecureCodecName("OMX.amlogic.hevc.decoder.awesome2"));
        assertEquals("H.265", com.localcast.pro.utils.CodecUtils.getCodecDisplayLabel("hevc"));
        assertEquals("H.264", com.localcast.pro.utils.CodecUtils.getCodecDisplayLabel("avc"));
    }
}
