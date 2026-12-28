package com.github.damontecres.wholphin.test

import com.github.damontecres.wholphin.preferences.InterfacePreferences
import com.github.damontecres.wholphin.preferences.SubtitlePreferences
import com.github.damontecres.wholphin.preferences.resetSubtitles
import com.github.damontecres.wholphin.ui.preferences.subtitle.shouldEnableSeparateHdrToggle
import org.junit.Assert
import org.junit.Test

class TestSubtitleHdrMigration {
    private fun subtitles(block: SubtitlePreferences.Builder.() -> Unit): SubtitlePreferences =
        SubtitlePreferences
            .newBuilder()
            .apply {
                resetSubtitles()
                block.invoke(this)
            }.build()

    private fun shouldSeparate(
        sdr: SubtitlePreferences,
        hdr: SubtitlePreferences,
    ): Boolean =
        InterfacePreferences
            .newBuilder()
            .apply {
                subtitlesPreferences = sdr
                hdrSubtitlesPreferences = hdr
            }.build()
            .shouldEnableSeparateHdrToggle()

    @Test
    fun `only a customized HDR style different from SDR enables separate subtitles`() {
        val sdr = subtitles { fontSize = 60 }
        Assert.assertTrue(shouldSeparate(sdr, subtitles { fontSize = 30 }))
        Assert.assertFalse(shouldSeparate(sdr, subtitles { fontSize = 60 }))
        Assert.assertFalse(shouldSeparate(sdr, subtitles { }))
    }
}
