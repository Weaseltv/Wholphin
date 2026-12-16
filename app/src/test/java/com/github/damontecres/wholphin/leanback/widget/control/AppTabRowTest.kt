package com.github.damontecres.wholphin.leanback.widget.control

import android.app.Activity
import android.app.Application
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import com.github.damontecres.wholphin.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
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
}
