package com.github.damontecres.wholphin.test

import com.github.damontecres.wholphin.services.DisplayMode
import com.github.damontecres.wholphin.services.RefreshRateService
import org.junit.Assert
import org.junit.Test

class TestDisplayModeChoice {
    companion object {
        val HD_60 = DisplayMode(0, 1920, 1080, 60f)
        val HD_30 = DisplayMode(1, 1920, 1080, 30f)
        val HD_24 = DisplayMode(2, 1920, 1080, 24f)

        val UHD_60 = DisplayMode(3, 3840, 2160, 60f)
        val UHD_30 = DisplayMode(4, 3840, 2160, 30f)
        val UHD_24 = DisplayMode(5, 3840, 2160, 24f)

        val HD720_60 = DisplayMode(6, 1280, 720, 60f)
        val HD720_30 = DisplayMode(7, 1280, 720, 30f)
        val HD720_24 = DisplayMode(8, 1280, 720, 24f)

        val ALL_MODES =
            listOf(
                UHD_24,
                UHD_30,
                UHD_60,
                HD_24,
                HD_30,
                HD_60,
                HD720_60,
                HD720_30,
                HD720_24,
            ).sortedWith(
                compareByDescending<DisplayMode>({ it.physicalWidth * it.physicalHeight })
                    .thenBy { it.refreshRateRounded },
            )
    }

    private fun expectMode(
        expected: DisplayMode,
        width: Int,
        height: Int,
        fps: Float,
        modes: List<DisplayMode> = ALL_MODES,
        refresh: Boolean = true,
        resolution: Boolean = true,
    ) {
        val selected =
            RefreshRateService.findDisplayMode(
                displayModes = modes,
                streamWidth = width,
                streamHeight = height,
                targetFrameRate = fps,
                refreshRateSwitch = refresh,
                resolutionSwitch = resolution,
            )
        Assert.assertEquals("$width x $height at $fps Hz, refresh=$refresh resolution=$resolution", expected, selected)
    }

    @Test
    fun `switching resolution matches the video while refresh alone keeps the highest resolution`() {
        expectMode(UHD_60, 1920, 1080, 60f, resolution = false)
        expectMode(HD_60, 1920, 1080, 60f)
        expectMode(UHD_30, 1920, 1080, 30f, resolution = false)
        expectMode(HD_30, 1920, 804, 30f, refresh = false)
    }

    @Test
    fun `fractional frame rates prefer the exact multiple over rounded 60 Hz`() {
        val fractional = DisplayMode(9, 1920, 1080, 59.940f)
        val modes = listOf(fractional, HD_60)
        expectMode(fractional, 1920, 1080, 29.970f, modes, resolution = false)
        expectMode(HD_60, 1920, 1080, 24f, modes, resolution = false)
    }

    @Test
    fun `resolution switching fits cropped and smaller sources`() {
        expectMode(HD720_30, 1280, 720, 30f, refresh = false)
        expectMode(HD720_30, 1280, 548, 30f, refresh = false)
        expectMode(HD720_30, 640, 480, 30f, refresh = false)
        expectMode(HD720_30, 960, 720, 30f, refresh = false)
        expectMode(HD720_24, 960, 720, 24f, refresh = false)
    }

    @Test
    fun `24 fps falls back to 60 Hz when an exact match is unavailable`() {
        expectMode(UHD_60, 1920, 1080, 24f, listOf(UHD_60, HD_60, HD_30), resolution = false)
        expectMode(HD_60, 1920, 1080, 24f, listOf(HD_60, HD_30))
    }

    @Test
    fun `an exact refresh rate wins over an exact resolution`() {
        expectMode(HD_24, 1280, 720, 24f, listOf(HD_24, HD720_60))
        expectMode(HD_30, 1280, 720, 30f, listOf(HD_30, HD720_60))
    }
}
