package com.github.damontecres.wholphin.leanback.widget.control

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class AppTabRowTest {
    @Test
    fun hiddenTabsLetTheUiIdleAndScrollToTheLatestSelectionWhenShown() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.Theme_Wholphin)
        val tabs = AppTabRow(activity).apply { visibility = View.GONE }
        activity.setContentView(FrameLayout(activity).apply { addView(tabs, 400, 140) })
        val main = shadowOf(Looper.getMainLooper())
        val titles = List(10) { "Collection $it" }
        tabs.setTabs(titles, 0)
        tabs.selectedIndex = 5
        tabs.selectedIndex = titles.lastIndex
        // Fail before idleFor if hidden controls endlessly post more work to the current frame.
        for (step in 1..1_000) {
            if (main.isIdle) break
            main.runOneTask()
        }
        assertTrue("The hidden tab row never let the UI idle", main.isIdle)
        main.idleFor(Duration.ofMillis(250))
        assertFalse(tabs.isLaidOut)
        assertEquals(0, tabs.scrollX)
        tabs.visibility = View.VISIBLE
        main.idleFor(Duration.ofMillis(250))
        assertTrue(tabs.scrollX > 0)
        val last = requireNotNull(tabs.tabAt(titles.lastIndex))
        val visible = Rect()
        assertTrue(last.getLocalVisibleRect(visible))
        assertEquals(last.width, visible.width())

        // Replacing labels keeps the same selection but changes all its offsets.
        tabs.setTabs(titles.map { "Longer $it" }, titles.lastIndex)
        main.idleFor(Duration.ofMillis(250))
        val replaced = requireNotNull(tabs.tabAt(titles.lastIndex))
        assertTrue(replaced.getLocalVisibleRect(visible))
        assertEquals(replaced.width, visible.width())
    }

    /** A show with many seasons: the page lets the row draw past its edges, so scrolled tabs reached the side menu */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun scrolledTabsNeverShowOverTheSideMenu() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.Theme_Wholphin)
        val menuWidth = 84
        val tabs = AppTabRow(activity)
        val page =
            FrameLayout(activity).apply {
                clipChildren = false
                addView(tabs, FrameLayout.LayoutParams(600, 140).apply { marginStart = menuWidth })
            }
        activity.setContentView(page)
        tabs.setTabs(List(20) { "Season $it" }, 0)
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofMillis(250))
        val rowStart = IntArray(2).also(tabs::getLocationInWindow)[0] - IntArray(2).also(page::getLocationInWindow)[0]
        // Part of a tab is before the row's start edge
        val tab = requireNotNull(tabs.tabAt(9))
        tabs.scrollTo(tab.left + tab.width / 2, 0)
        assertTrue(tabs.scrollX > 0)

        val drawn = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
        page.draw(Canvas(drawn))

        fun painted(columns: IntRange) = columns.any { x -> (0 until 140).any { y -> Color.alpha(drawn.getPixel(x, y)) != 0 } }
        assertTrue("The row itself is drawn", painted(rowStart until rowStart + 300))
        assertFalse("Nothing is drawn over the menu", painted(0 until rowStart))
    }

    @Test
    fun aFocusedTabKeepsRoomForItsGlowAtTheStartEdge() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.Theme_Wholphin)
        val tabs = AppTabRow(activity)
        activity.setContentView(FrameLayout(activity).apply { addView(tabs, 600, 140) })
        tabs.setTabs(List(20) { "Season $it" }, 15)
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofMillis(250))
        val room = if (AppTheme.isNeon) 20 else 0

        for (index in 15 downTo 5) {
            val tab = requireNotNull(tabs.tabAt(index))
            assertTrue(tab.requestFocus())
            main.idleFor(Duration.ofMillis(500))
            assertTrue("Tab $index", tab.left - tabs.scrollX >= room)
        }
    }
}
