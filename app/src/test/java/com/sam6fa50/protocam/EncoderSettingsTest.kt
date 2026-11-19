package com.sam6fa50.protocam

import android.content.Intent
import android.media.MediaCodecInfo
import android.media.MediaFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EncoderSettingsTest {
    @Test
    fun noExtrasKeepsShippedDefaults() {
        val settings = EncoderSettings.from(Intent())
        assertTrue(settings.isDefault)
        assertEquals(MediaFormat.MIMETYPE_VIDEO_AVC, settings.mime)
        assertEquals(1f, settings.keyFrameIntervalSeconds(100))
        assertEquals("", settings.tag())
        assertEquals("", settings.fileSuffix())
        assertTrue(LaunchRequest.from(Intent()).encoder.isDefault)
    }

    @Test
    fun parsesAllOverrides() {
        val intent = Intent()
            .putExtra("encoder_codec", "HEVC")
            .putExtra("encoder_bitrate_mbps", 50f)
            .putExtra("encoder_gop_frames", 37)
            .putExtra("encoder_profile", "high")
            .putExtra("encoder_rate_mode", "vbr")
        val settings = LaunchRequest.from(intent).encoder
        assertEquals(EncoderSettings.VideoCodec.HEVC, settings.codec)
        assertEquals(MediaFormat.MIMETYPE_VIDEO_HEVC, settings.mime)
        assertEquals(50_000_000, settings.bitRate)
        assertEquals(37, settings.gopFrames)
        assertEquals(0.37f, settings.keyFrameIntervalSeconds(100), 1e-6f)
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, settings.profile?.value)
        assertEquals(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, settings.rateMode?.value)
        assertEquals("_enc-hevc-50M-gop37-high-vbr", settings.fileSuffix())
        assertEquals("codec=hevc,bitrate=50.0M,gop=37,profile=high,rate=vbr", settings.tag())
    }

    @Test
    fun integerBitrateExtraIsAccepted() {
        val settings = EncoderSettings.from(Intent().putExtra("encoder_bitrate_mbps", 20))
        assertEquals(20_000_000, settings.bitRate)
        assertEquals("_enc-20M", settings.fileSuffix())
    }

    @Test
    fun gopSpecialValues() {
        val allIntra = EncoderSettings.from(Intent().putExtra("encoder_gop_frames", 0))
        assertEquals(0f, allIntra.keyFrameIntervalSeconds(100))
        assertEquals("_enc-gop0", allIntra.fileSuffix())
        val firstOnly = EncoderSettings.from(Intent().putExtra("encoder_gop_frames", -1))
        assertEquals(-1f, firstOnly.keyFrameIntervalSeconds(100))
        assertEquals("_enc-gopfirst", firstOnly.fileSuffix())
        // Anything below -1 is a typo, not a request.
        assertNull(EncoderSettings.from(Intent().putExtra("encoder_gop_frames", -5)).gopFrames)
    }

    @Test
    fun boundsAndUnknownNamesAreIgnoredOrClamped() {
        val settings = EncoderSettings.parse("vp9", 9000f, null, "extended", "cq")
        assertNull(settings.codec)
        assertEquals(400_000_000, settings.bitRate)
        assertNull(settings.profile)
        assertNull(settings.rateMode)
        assertFalse(settings.isDefault)
        assertEquals(1_000_000, EncoderSettings.parse(null, 0.1f, null, null, null).bitRate)
        assertNull(EncoderSettings.parse(null, -3f, null, null, null).bitRate)
    }
}
