package com.github.damontecres.wholphin.services

import android.util.Log
import com.github.damontecres.wholphin.ui.detail.DebugViewModel
import com.github.damontecres.wholphin.ui.detail.LogcatLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RefreshRateAndDiagnosticsTest {
    @Test
    fun `23_976 stream matches 23_98 display mode instead of falling back to 59_94`() {
        val modes =
            listOf(
                DisplayMode(modeId = 1, physicalWidth = 3840, physicalHeight = 2160, refreshRate = 59.940f),
                DisplayMode(modeId = 2, physicalWidth = 3840, physicalHeight = 2160, refreshRate = 23.980f),
                DisplayMode(modeId = 3, physicalWidth = 3840, physicalHeight = 2160, refreshRate = 24.000f),
            )
        val picked =
            RefreshRateService.findDisplayMode(
                displayModes = modes,
                streamWidth = 1920,
                streamHeight = 1080,
                targetFrameRate = 23.976025f,
                refreshRateSwitch = true,
                resolutionSwitch = false,
            )
        assertEquals(2, picked?.modeId)
    }

    @Test
    fun `exact 23_976 display mode is preferred over 23_98`() {
        val modes =
            listOf(
                DisplayMode(modeId = 1, physicalWidth = 3840, physicalHeight = 2160, refreshRate = 59.940f),
                DisplayMode(modeId = 2, physicalWidth = 3840, physicalHeight = 2160, refreshRate = 23.980f),
                DisplayMode(modeId = 3, physicalWidth = 3840, physicalHeight = 2160, refreshRate = 23.976f),
            )
        val picked =
            RefreshRateService.findDisplayMode(
                displayModes = modes,
                streamWidth = 1920,
                streamHeight = 1080,
                targetFrameRate = 23.976025f,
                refreshRateSwitch = true,
                resolutionSwitch = false,
            )
        assertEquals(3, picked?.modeId)
    }

    @Test
    fun `collapseRepetitiveLines summarizes VideoRenderQualityTracker spam without dropping startup lines`() {
        val input =
            buildList {
                add(LogcatLine(Log.INFO, "Wholphin: Playback decision: DIRECT_PLAY"))
                repeat(50) {
                    add(LogcatLine(Log.WARN, "VideoRenderQualityTracker: Rendered frame is earlier than the next expected frame"))
                }
                add(LogcatLine(Log.INFO, "Preload: storedBytes=1000"))
            }
        val collapsed = DebugViewModel.collapseRepetitiveLines(input)
        assertEquals(4, collapsed.size)
        assertTrue(collapsed[0].text.contains("DIRECT_PLAY"))
        assertTrue(collapsed[2].text.contains("repeated 49 more times"))
        assertTrue(collapsed[3].text.contains("storedBytes=1000"))
    }
}
