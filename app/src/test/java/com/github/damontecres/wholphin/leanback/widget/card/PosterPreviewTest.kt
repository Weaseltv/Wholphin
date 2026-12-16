package com.github.damontecres.wholphin.leanback.widget.card

import android.app.Application
import android.graphics.Color
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class PosterPreviewTest {
    @Test
    fun aSingleColorSurvivesTheRoundTripAndTheNextCardReusesIt() =
        runBlocking {
            // One DC coefficient, RGB 52 78 BA in hex, with no AC components.
            val hash = "009bk%"
            val preview = requireNotNull(PosterPreview.decode(hash))
            assertEquals(16, preview.width)
            assertEquals(16, preview.height)
            assertEquals(Color.rgb(0x52, 0x78, 0xba), preview.getPixel(0, 0))
            assertEquals(preview.getPixel(0, 0), preview.getPixel(15, 15))
            assertSame(preview, PosterPreview.cached(hash))
            assertSame(preview, PosterPreview.decode(hash))
        }

    @Test
    fun aHorizontalRedGradientIsNeitherFlatNorTransposed() =
        runBlocking {
            // Two horizontal components. Only the red channel has a nonzero AC term.
            val preview = requireNotNull(PosterPreview.decode("1~Dvfy|c"))
            val left = preview.getPixel(0, 0)
            val right = preview.getPixel(15, 0)
            assertTrue(Color.red(left) > Color.red(right))
            assertEquals(Color.green(left), Color.green(right))
            assertEquals(Color.blue(left), Color.blue(right))
            assertEquals(left, preview.getPixel(0, 15))
        }

    @Test
    fun malformedOrOversizedHashesLeaveTheNeutralPlaceholder() =
        runBlocking {
            for (hash in listOf("", "009bk", "009bk!", "009bk%00", "1~Dvfy", "}" + "0".repeat(23), "|" + "0".repeat(166))) {
                assertNull(PosterPreview.decode(hash))
                assertNull(PosterPreview.cached(hash))
            }
        }
}
