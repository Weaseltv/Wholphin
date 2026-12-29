package com.github.damontecres.wholphin.util.profile

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import io.mockk.mockk
import org.jellyfin.sdk.model.api.DlnaProfileType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioCodecSupportTest {
    private fun support(
        mediaCodec: Set<String> = emptySet(),
        ffmpeg: Set<String> = emptySet(),
        passthrough: Set<Int> = emptySet(),
    ) = AudioCodecSupport(
        hasMediaCodecDecoder = { it in mediaCodec },
        ffmpegSupports = { it in ffmpeg },
        passthroughSupports = { it in passthrough },
    )

    @Test
    fun `ungated codecs are always supported`() {
        val support = support()
        assertTrue(support.isSupported(Codec.Audio.AAC))
        assertTrue(support.isSupported(Codec.Audio.MP3))
        assertTrue(support.isSupported(Codec.Audio.FLAC))
        assertTrue(support.isSupported(Codec.Audio.OPUS))
    }

    @Test
    fun `dolby and dts codecs need a decode path`() {
        val support = support()
        assertFalse(support.isSupported(Codec.Audio.AC3))
        assertFalse(support.isSupported(Codec.Audio.EAC3))
        assertFalse(support.isSupported(Codec.Audio.DTS))
        assertFalse(support.isSupported(Codec.Audio.DCA))
        assertFalse(support.isSupported(Codec.Audio.TRUEHD))
        assertFalse(support.isSupported(Codec.Audio.MLP))
        assertFalse(support.isSupported(Codec.Audio.ALAC))
    }

    @Test
    fun `mediacodec decoder enables codec`() {
        val support = support(mediaCodec = setOf(MimeTypes.AUDIO_E_AC3))
        assertTrue(support.isSupported(Codec.Audio.EAC3))
        assertFalse(support.isSupported(Codec.Audio.AC3))
    }

    @Test
    fun `ffmpeg extension enables codec`() {
        val support = support(ffmpeg = setOf(MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_DTS))
        assertTrue(support.isSupported(Codec.Audio.AC3))
        assertTrue(support.isSupported(Codec.Audio.EAC3))
        assertTrue(support.isSupported(Codec.Audio.DTS))
        assertTrue(support.isSupported(Codec.Audio.DCA))
        assertFalse(support.isSupported(Codec.Audio.TRUEHD))
    }

    @Test
    fun `passthrough enables codec`() {
        val support = support(passthrough = setOf(C.ENCODING_E_AC3))
        assertTrue(support.isSupported(Codec.Audio.EAC3))
        assertFalse(support.isSupported(Codec.Audio.AC3))
    }

    @Test
    fun `device profile drops unsupported audio codecs`() {
        val profile =
            createDeviceProfile(
                mediaTest = mockk(relaxed = true),
                maxBitrate = 20_000_000,
                isAC3Enabled = true,
                downMixAudio = false,
                assDirectPlay = false,
                pgsDirectPlay = false,
                dolbyVisionELDirectPlay = false,
                decodeAv1 = false,
                jellyfinTenEleven = true,
                preferAc3ForSurround = false,
                audioCodecSupport = support(ffmpeg = setOf(MimeTypes.AUDIO_AC3)),
            )
        val video = profile.directPlayProfiles.single { it.type == DlnaProfileType.VIDEO }
        val advertised = requireNotNull(video.audioCodec).split(',')
        assertTrue(Codec.Audio.AAC in advertised)
        assertTrue(Codec.Audio.AC3 in advertised)
        assertFalse(Codec.Audio.EAC3 in advertised)
    }
}
