package com.github.damontecres.wholphin.leanback.home

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.core.view.descendants
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.HomeRowConfig
import com.github.damontecres.wholphin.data.model.HomeRowViewOptions
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.CardDimens
import com.github.damontecres.wholphin.leanback.widget.card.CardFrameView
import com.github.damontecres.wholphin.leanback.widget.card.CardImages
import com.github.damontecres.wholphin.leanback.widget.card.CardRowView
import com.github.damontecres.wholphin.leanback.widget.card.PendingPosterRowView
import com.github.damontecres.wholphin.preferences.AppThemeColors
import com.github.damontecres.wholphin.services.HomeRowConfigDisplay
import com.github.damontecres.wholphin.services.ImageUrlService
import com.github.damontecres.wholphin.ui.data.RowColumn
import com.github.damontecres.wholphin.ui.util.StringStringProvider
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import com.github.damontecres.wholphin.util.LoadingState
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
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
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class PendingPosterRowTest {
    private val originalTheme = AppTheme.theme
    private val callbacks = mockk<HomeRowsCallbacks>(relaxed = true)
    private val title = StringStringProvider("Row")
    private val pending = HomeRowLoadingState.Pending(title)
    private val item = BaseItem(BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.MOVIE, name = "Ready"))
    private val ready = HomeRowLoadingState.Success(title, listOf(item), showViewMore = false)
    private lateinit var home: HomeRowsView

    @Before
    fun setup() {
        AppTheme.update(AppThemeColors.WEASELTV)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.Theme_Wholphin)
        val images = mockk<ImageUrlService>(relaxed = true)
        mockkObject(CardImages)
        every { CardImages.imageUrlService(any()) } returns images
        every { callbacks.requestInitialFocus(any()) } answers { firstArg<View>().requestFocus() }
        home = HomeRowsView(activity)
        home.splitHomeTitles = true
        home.callbacks = callbacks
        activity.setContentView(home)
        settle()
    }

    @After
    fun tearDown() {
        unmockkObject(CardImages)
        AppTheme.update(originalTheme)
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))

    @Test
    fun pendingUsesUpdatedRowSettingsAndMatchesTheRealStripWithoutRequestingImages() {
        val rows = listOf(pending)

        fun settings(options: HomeRowViewOptions) = listOf(HomeRowConfigDisplay(0, title, HomeRowConfig.ContinueWatchingCombined(options)))
        home.submit(rows, null, LoadingState.Loading, settings(HomeRowViewOptions(heightDp = 120)))
        settle()
        val before = home.descendants.filterIsInstance<PendingPosterRowView>().single()
        assertEquals(120, before.getChildAt(1).height)
        assertFalse(before.hasFocusable())
        assertFalse(before.requestFocus())
        assertFalse(before.isClickable)
        assertTrue(before.contentDescription.toString().contains(home.context.getString(R.string.loading)))

        val options = HomeRowViewOptions(heightDp = 156, edgePaddingDp = 11, dividerGapDp = 15, verticalPaddingDp = 22)
        val updated = settings(options)
        home.submit(rows, null, LoadingState.Loading, updated)
        settle()
        val waiting = home.descendants.filterIsInstance<PendingPosterRowView>().single()
        val strip = waiting.getChildAt(1)
        val height = waiting.height
        assertEquals(156, strip.height)
        assertEquals(CardDimens.NEON_RULE_INSET_START_DP + 11, strip.left)
        verify(exactly = 0) { CardImages.imageUrlService(any()) }

        home.submit(listOf(ready.copy(viewOptions = options, rowType = updated.single().config)), null, LoadingState.Success, updated)
        settle()
        val real = home.descendants.filterIsInstance<CardRowView>().single()
        assertEquals(real.height, height)
        assertEquals(real.strip.top + real.strip.paddingTop, strip.top)
        assertEquals(real.strip.left + real.strip.paddingStart, strip.left)
        assertTrue(home.descendants.none { it is PendingPosterRowView })
    }

    @Test
    fun kidsKeepTheFirstRowSpaceWhenAnotherRowArrivesBeforeIt() {
        // Keep the shell's entry focus until Home explicitly takes it.
        val entry = View(home.context).apply { isFocusable = true }
        (home.parent as ViewGroup).addView(entry, 1, 1)
        assertTrue(entry.requestFocus())
        val keys = listOf("first", "second")
        home.submit(listOf(pending, ready), keys, LoadingState.Loading)
        settle()
        assertTrue(entry.isFocused)
        val strip = home.descendants.filterIsInstance<PendingPosterRowView>().single()
        assertTrue(strip.height > 0)
        assertFalse(strip.hasFocusable())
        home.submit(listOf(ready, ready), keys, LoadingState.Success)
        settle()
        assertTrue(home.findFocus() is CardFrameView)
        assertEquals(RowColumn(0, 0), home.position)
    }

    @Test
    fun earlierLoadingRowsNeverObscureOrTakeFocusFromTheFirstClickableTitle() {
        home.submit(listOf(pending, HomeRowLoadingState.Loading(title), pending, ready), null, LoadingState.Loading)
        settle()
        val first = requireNotNull(home.findFocus())
        assertTrue(first is CardFrameView)
        assertEquals(RowColumn(3, 0), home.position)
        assertTrue(home.descendants.none { it is PendingPosterRowView })
        assertTrue(first.performClick())
        verify(exactly = 1) { callbacks.onClickItem(RowColumn(3, 0), item) }

        val empty = ready.copy(items = emptyList())
        home.submit(listOf(empty, empty, empty, ready), null, LoadingState.Success)
        settle()
        assertSame(first, home.findFocus())
        assertTrue(home.descendants.none { it is PendingPosterRowView })
    }
}
