package com.github.damontecres.wholphin.leanback.library

import android.app.Application
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.leanback.shell.DestinationFragment
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.leanback.widget.card.CardFrameView
import com.github.damontecres.wholphin.leanback.widget.card.CardImages
import com.github.damontecres.wholphin.leanback.widget.control.LoadingPageView
import com.github.damontecres.wholphin.leanback.widget.text.HeaderDimens
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.AppThemeColors
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.ImageUrlService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.ShowOverviews
import com.github.damontecres.wholphin.services.showOverviews
import com.github.damontecres.wholphin.ui.components.RecommendedState
import com.github.damontecres.wholphin.ui.components.RecommendedViewModel
import com.github.damontecres.wholphin.ui.util.StringStringProvider
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import com.github.damontecres.wholphin.util.LoadingState
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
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

/** Use the real tab buttons, Leanback rows and nested card frames, with a session supplied by the test. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class RecommendedInteractionTest {
    private val originalTheme = AppTheme.theme
    private val navigation = mockk<NavigationManager>(relaxed = true)
    private val model = mockk<RecommendedViewModel>(relaxed = true)
    private val movie = BaseItem(BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.MOVIE, name = "First"))
    private val series = BaseItem(BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.SERIES, name = "Second"))
    private val row = HomeRowLoadingState.Success(StringStringProvider("Row"), listOf(movie, series), showViewMore = false)
    private lateinit var content: RecommendedContentView
    private lateinit var page: LibraryTabbedPageView
    private lateinit var menu: View
    private var lastVisualRow = -1

    @Before
    fun setup() {
        AppTheme.update(AppThemeColors.WEASELTV)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setTheme(R.style.Theme_Wholphin)
        val images = mockk<ImageUrlService>(relaxed = true)
        val overviews = mockk<ShowOverviews>(relaxed = true)
        mockkObject(CardImages)
        every { CardImages.imageUrlService(any()) } returns images
        mockkStatic(::showOverviews)
        every { showOverviews(any()) } returns overviews
        every { model.navigationManager } returns navigation
        every { model.currentSession } returns true
        every { model.savedPosition(any()) } returns null
        val fragment = mockk<DestinationFragment>()
        every { fragment.pageStyle } returns PageStyle()
        every { fragment.preferences } returns UserPreferences(AppPreferences.getDefaultInstance(), null)
        every { fragment.viewLifecycleOwner } returns activity
        every { fragment.isTopScreen } returns true
        page = LibraryTabbedPageView(activity, listOf("Recommended", "Library"), createContent = { content })
        content =
            RecommendedContentView(
                activity,
                fragment,
                page,
                model,
                mockk(relaxed = true),
                splitTitles = true,
                headerBox = HeaderDimens.recommended(),
                onFocusPosition = {
                    lastVisualRow = it.row
                    page.setShowTabs(it.row < 1)
                },
            )
        menu = View(activity).apply { isFocusable = true }
        activity.setContentView(
            FrameLayout(activity).apply {
                addView(page)
                addView(menu, FrameLayout.LayoutParams(40, 40))
            },
        )
        settle()
        assertTrue(menu.requestFocus())
        // The shell can assign initial focus before the remembered-tab query finishes.
        assertTrue(page.focusSelectedTab())
    }

    @After
    fun cleanup() {
        AppTheme.update(originalTheme)
        unmockkStatic(::showOverviews)
        unmockkObject(CardImages)
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))

    private fun load() {
        page.select(0)
        content.bind(RecommendedState())
        content.bind(RecommendedState(LoadingState.Loading))
        settle()
        assertSame(page.tabRow.tabAt(0), page.findFocus())
    }

    private fun show(vararg states: HomeRowLoadingState) {
        content.bind(RecommendedState(LoadingState.Success, states.toList()))
    }

    private fun focused(item: BaseItem): View {
        val card = requireNotNull(page.findFocus())
        assertTrue("Expected a title, got $card", card is CardFrameView)
        assertEquals(item.name, card.contentDescription)
        assertTrue(card.performClick())
        verify { navigation.navigateTo(item.destination()) }
        return card
    }

    @Test
    fun firstEntryHandsDefaultTabFocusToTheFirstUsableRow() {
        load()
        show(HomeRowLoadingState.Loading(StringStringProvider("Waiting")), row)
        settle()
        val card = focused(movie)
        assertFalse(content.descendants.any { it is LoadingPageView })
        assertEquals(0, lastVisualRow)
        show(row.copy(title = StringStringProvider("Waiting"), items = listOf(series)), row)
        settle()
        assertSame(card, focused(movie))
        assertEquals(1, lastVisualRow)
    }

    @Test
    fun deliberateTabNavigationBeforeSelectionOrLayoutKeepsFocusEvenWhenItReturnsToRecommended() {
        page.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        assertTrue(page.tabRow.tabAt(1)!!.requestFocus())
        assertTrue(page.tabRow.tabAt(0)!!.requestFocus())
        load()
        show(row)
        settle()
        assertSame(page.tabRow.tabAt(0), page.findFocus())
    }

    @Test
    fun drawerMoveBetweenBindingAndLayoutCancelsTheHandoff() {
        load()
        show(row)
        assertTrue(menu.requestFocus())
        settle()
        assertTrue(menu.isFocused)
    }

    @Test
    fun hiddenPageCannotTakeFocusAndAChangedSessionCannotRestoreIt() {
        load()
        show(row)
        content.cancelEntry()
        settle()
        assertSame(page.tabRow.tabAt(0), page.findFocus())
        every { model.currentSession } returns false
        assertFalse(page.focusRecommended(restoring = false, last = null))
    }

    @Test
    fun retainedPageRefocusesTheSameAttachedCardImmediatelyAndRestoresAnIntentionalTabSeparately() {
        page.select(0)
        show(row)
        settle()
        val second = content.descendants.filterIsInstance<CardFrameView>().first { it.contentDescription == series.name }
        assertTrue(second.requestFocus())
        assertTrue(menu.requestFocus())
        content.cancelEntry()
        assertTrue(page.focusRecommended(restoring = false, last = second))
        assertSame(second, focused(series))
        val tab = page.tabRow.tabAt(1)!!
        assertTrue(tab.requestFocus())
        assertFalse(page.focusRecommended(restoring = true, last = tab))
        settle()
        assertTrue(tab.isFocused)
    }
}
