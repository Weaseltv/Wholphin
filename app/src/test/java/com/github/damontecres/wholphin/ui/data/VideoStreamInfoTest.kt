package com.github.damontecres.wholphin.ui.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.test.TestTracks
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The picture size lines of the media information dialog */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [30])
class VideoStreamInfoTest {
    private val resources = ApplicationProvider.getApplicationContext<Context>().resources

    /** The resolution and aspect ratio shown for a video of this size, and how many lines there are in all */
    private fun lines(
        width: Int?,
        height: Int?,
    ): Triple<String?, String?, Int> {
        val stream =
            TestTracks
                .Builder()
                .addVideo()
                .buildMediaSourceInfo()
                .mediaStreams!!
                .single()
                .copy(width = width, height = height, codec = "h264")
        val info = buildVideoStreamInfo(resources, stream)
        val shown = info.toMap()
        return Triple(shown[resources.getString(R.string.resolution)], shown[resources.getString(R.string.aspect_ratio)], info.size)
    }

    @Test
    fun `a video with a zero size leaves only the aspect ratio out`() {
        val (_, _, all) = lines(1920, 1080)
        assertEquals(Triple("0x0", null, all - 1), lines(0, 0))
        assertEquals(Triple("0x1080", null, all - 1), lines(0, 1080))
        assertEquals(Triple("1920x0", null, all - 1), lines(1920, 0))
    }

    @Test
    fun `ordinary sizes show both, an unknown one neither`() {
        val (resolution, ratio, all) = lines(1920, 1080)
        assertEquals("1920x1080", resolution)
        assertEquals("16:9", ratio)
        assertEquals(Triple(null, null, all - 2), lines(null, null))
    }
}
