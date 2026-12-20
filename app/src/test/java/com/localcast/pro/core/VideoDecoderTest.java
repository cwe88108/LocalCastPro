package com.localcast.pro.core;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VideoDecoderTest {

    @Test
    public void rejectsAmlogicCorruptMiniOutputSizes() {
        assertTrue(VideoDecoder.isAnomalousOutputSize(16, 448, 1728, 1080));
        assertTrue(VideoDecoder.isAnomalousOutputSize(64, 64, 1920, 1080));
        assertTrue(VideoDecoder.isAnomalousOutputSize(160, 144, 1728, 1080));
    }

    @Test
    public void allowsLegitimateResolutionsAndRotations() {
        assertFalse(VideoDecoder.isAnomalousOutputSize(1728, 1080, 1728, 1080));
        assertFalse(VideoDecoder.isAnomalousOutputSize(672, 1080, 1728, 1080));
        assertFalse(VideoDecoder.isAnomalousOutputSize(864, 1920, 1920, 864));
        assertFalse(VideoDecoder.isAnomalousOutputSize(1280, 720, 1920, 1080));
    }

    @Test
    public void blocksInputImmediatelyWhenMarkedBlocked() {
        VideoDecoder decoder = new VideoDecoder();
        assertFalse(decoder.isInputBlocked());
        decoder.blockInput();
        assertTrue(decoder.isInputBlocked());
    }
}
