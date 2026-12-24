package com.github.damontecres.wholphin.leanback.widget.text

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.preferences.AppThemeColors
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

/** The header of a detail page is sized for the page's first row, also when that row comes after the page shows */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class DetailPageLayoutTest {
    private val originalTheme = AppTheme.theme
    private lateinit var activity: Activity
    private lateinit var column: LinearLayout
    private lateinit var viewport: DetailViewport

    @Before
    fun setup() {
        AppTheme.update(AppThemeColors.WEASELTV)
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.Theme_Wholphin)
        column =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(FittedDetailHeaderLayout(activity, reservedHeightDp = 100f).apply { addView(View(activity)) })
            }
        val page = DetailPageLayout(activity).apply { addView(column, ViewGroup.LayoutParams(MATCH, MATCH)) }
        activity.setContentView(page)
        viewport = requireNotNull(column.detailViewport())
    }

    @After
    fun cleanup() {
        AppTheme.update(originalTheme)
    }

    private fun idleFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun addRow(height: Int) {
        val row = View(activity).apply { reportDetailRowHeight() }
        column.addView(row, LinearLayout.LayoutParams(MATCH, height))
    }

    @Test
    fun aRowJustAfterThePageShowsStillSizesTheHeader() {
        idleFor(180)
        assertFalse(viewport.isLocked)
        addRow(150)
        idleFor(60)
        assertEquals(150, viewport.lockedRowHeightPx)
    }

    @Test
    fun aRowMuchLaterLeavesTheHeaderAsShown() {
        idleFor(600)
        assertTrue(viewport.isLocked)
        val shown = viewport.lockedRowHeightPx
        addRow(150)
        idleFor(100)
        assertEquals(shown, viewport.lockedRowHeightPx)
    }

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    }
}
