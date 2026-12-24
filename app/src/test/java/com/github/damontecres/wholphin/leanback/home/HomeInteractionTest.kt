package com.github.damontecres.wholphin.leanback.home

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import androidx.core.view.descendants
import androidx.leanback.widget.VerticalGridView
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.leanback.shell.PageContainer
import com.github.damontecres.wholphin.leanback.shell.SideMenuView
import com.github.damontecres.wholphin.leanback.widget.card.CardFrameView
import com.github.damontecres.wholphin.leanback.widget.card.CardImages
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.ImageUrlService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.ShowOverviews
import com.github.damontecres.wholphin.services.StreamingCollections
import com.github.damontecres.wholphin.services.showOverviews
import com.github.damontecres.wholphin.ui.main.HomeState
import com.github.damontecres.wholphin.ui.main.HomeViewModel
import com.github.damontecres.wholphin.ui.util.StringStringProvider
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import com.github.damontecres.wholphin.util.LoadingState
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import java.util.UUID

/** Exercise Home's real submit, pre-draw, Leanback layout, focus and click handlers without a signed-in activity. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class HomeInteractionTest {
    private lateinit var controller: ActivityController<Activity>
    private lateinit var home: HomeFragment
    private lateinit var root: FrameLayout
    private lateinit var pages: PageContainer
    private lateinit var entry: View
    private lateinit var other: View
    private val navigation = mockk<NavigationManager>(relaxed = true)
    private val model = mockk<HomeViewModel>(relaxed = true)
    private val rows get() = root.getChildAt(0) as HomeRowsView
    private val rowCount get() =
        rows.descendants
            .filterIsInstance<VerticalGridView>()
            .first()
            .adapter!!
            .itemCount
    private val first = movie("First")
    private val second = movie("Second")
    private val empty = row(null)

    private fun movie(name: String) = BaseItem(BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.MOVIE, name = name))

    private fun row(item: BaseItem?) = HomeRowLoadingState.Success(StringStringProvider("Row"), listOfNotNull(item), showViewMore = false)

    @Before
    fun setUp() {
        controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        activity.setTheme(R.style.Theme_Wholphin)
        val images = mockk<ImageUrlService>(relaxed = true)
        val overviews = mockk<ShowOverviews>(relaxed = true)
        mockkObject(CardImages)
        every { CardImages.imageUrlService(any()) } returns images
        mockkStatic(::showOverviews)
        every { showOverviews(any()) } returns overviews
        every { model.canShow(any()) } returns true
        every { model.navigationManager } returns navigation

        // Only supply the Hilt host dependencies. Use the production fragment's rendering and callbacks.
        home = spyk(HomeFragment())
        every { home.requireContext() } returns activity
        every { home.preferences } returns UserPreferences(AppPreferences.getDefaultInstance(), null)
        ReflectionHelpers.setField(home, "viewModel\$delegate", lazyOf(model))
        home.coachMarkTour = mockk(relaxed = true)
        home.isTopScreen = true
        root = home.onCreateView(activity.layoutInflater, null, null) as FrameLayout
        every { home.view } returns root
        val menu = SideMenuView(activity)
        entry = View(activity).apply { isFocusable = true }
        other = View(activity).apply { isFocusable = true }
        menu.addView(entry, FrameLayout.LayoutParams(60, 48))
        menu.addView(other, FrameLayout.LayoutParams(60, 48).apply { topMargin = 48 })
        pages = PageContainer(activity).apply { addView(root) }
        activity.setContentView(
            FrameLayout(activity).apply {
                addView(pages)
                addView(menu)
            },
        )
        settle()
        assertTrue(entry.requestFocus())
        home.onScreenFocus(restoring = false)
    }

    @After
    fun tearDown() {
        unmockkStatic(::showOverviews)
        unmockkObject(CardImages)
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))

    // Do the first layout without running queued work or advancing the simulated clock.
    private fun layoutNow() {
        root.measure(
            View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 1280, 720)
    }

    private fun render(
        vararg states: HomeRowLoadingState,
        refreshState: LoadingState = LoadingState.Loading,
    ) {
        val state =
            HomeState.EMPTY.copy(
                loadingState = LoadingState.Success,
                refreshState = refreshState,
                homeRows = states.toList(),
            )
        ReflectionHelpers.callInstanceMethod<Void>(home, "render", ReflectionHelpers.ClassParameter.from(HomeState::class.java, state))
    }

    private fun focused(
        item: BaseItem,
        row: Int,
    ): View {
        val card = requireNotNull(rows.findFocus())
        assertTrue("Expected a focused title, found $card", card is CardFrameView)
        assertEquals(item.name, card.contentDescription)
        assertEquals(row, rows.position.row)
        assertEquals(0, rows.position.column)
        return card
    }

    @Test
    fun emptyViewsCanWaitForSessionApprovalWithoutAttachingOrTakingFocus() {
        assumeTrue(PerfFeatures.home)
        val loading = HomeState.EMPTY.copy(loadingState = LoadingState.Loading)
        ReflectionHelpers.callInstanceMethod<Void>(home, "render", ReflectionHelpers.ClassParameter.from(HomeState::class.java, loading))
        val loader = root.getChildAt(0)
        settle()
        val opening = requireNotNull(ReflectionHelpers.getField<Any?>(home, "prepared"))
        val blank = ReflectionHelpers.getField<HomeRowsView>(opening, "rows")
        val header = ReflectionHelpers.getField<HomeHeaderView>(opening, "header")
        assertNull(blank.parent)
        assertNull(header.parent)
        assertNull(blank.headerView)
        assertSame(loader, root.findFocus())
        every { model.canShow(any()) } returns false
        render(row(first))
        settle()
        assertNull(blank.parent)
        assertSame(loader, root.findFocus())
        every { model.canShow(any()) } returns true
        // The shell parks focus during a page handoff. A detached loading view must not
        // let Android choose an arbitrary button in this test's otherwise bare menu.
        assertTrue(pages.park())
        render(row(second))
        settle()
        assertSame(blank, rows)
        assertSame(header, rows.headerView)
        assertNull(ReflectionHelpers.getField<Any?>(home, "prepared"))
        focused(second, 0)
    }

    @Test
    fun onlyASettledStreamingCardCanPrepareItsSavedList() {
        controller.windowFocusChanged(true)
        every { home.isResumed } returns true
        val service =
            BaseItem(
                BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET, name = "Netflix", tags = listOf(StreamingCollections.TAG)),
            )
        render(row(service).copy(rowType = StreamingCollections.row), row(first), refreshState = LoadingState.Success)
        layoutNow()
        assertTrue(rows.hasWindowFocus())
        val card = focused(service, 0)
        verify(exactly = 0) { model.prepareService(any(), any()) }
        assertTrue(other.requestFocus())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        verify(exactly = 0) { model.prepareService(any(), any()) }
        assertTrue(card.requestFocus())
        verify(exactly = 0) { model.prepareService(any(), any()) }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        verify(exactly = 1) { model.prepareService(any(), service) }
        assertSame(card, rows.findFocus())
        verify(exactly = 0) { model.openCollection(any(), any()) }
        assertTrue(card.performClick())
        verify(exactly = 1) { model.openCollection(any(), match { it.openingCard === service }) }
    }

    @Test
    fun restingOnAServiceDuringRefreshPreparesOnlyAfterTheRowsFinish() {
        controller.windowFocusChanged(true)
        every { home.isResumed } returns true
        val service =
            BaseItem(
                BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET, name = "Netflix", tags = listOf(StreamingCollections.TAG)),
            )
        val streaming = row(service).copy(rowType = StreamingCollections.row)
        render(streaming, row(first))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        val card = focused(service, 0)
        verify(exactly = 0) { model.prepareService(any(), any()) }
        render(streaming, row(first), refreshState = LoadingState.Success)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertSame(card, rows.findFocus())
        verify(exactly = 1) { model.prepareService(any(), service) }
    }

    @Test
    fun aServiceKeepsFocusAndItsMenuWhenAnotherArrivesBeforeIt() {
        fun service(name: String) =
            BaseItem(BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET, name = name, tags = listOf(StreamingCollections.TAG)))
        val netflix = service("Netflix")
        val services = row(netflix).copy(rowType = StreamingCollections.row)
        render(services, row(first))
        settle()
        focused(netflix, 0)
        render(services.copy(items = listOf(service("New"), netflix)), row(first))
        settle()
        assertEquals("Netflix", rows.findFocus()?.contentDescription)
        assertEquals(1, rows.position.column)
        // Emptied services go; the place stays within the row
        render(services, row(first))
        settle()
        assertEquals("Netflix", rows.findFocus()?.contentDescription)
        assertEquals(0, rows.position.column)
    }

    @Test
    fun downCanEnterSavedServicesBeforeLaterRowsAttach() {
        assumeTrue(PerfFeatures.home)
        val tile =
            BaseItem(
                BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET, name = "Netflix", tags = listOf(StreamingCollections.TAG)),
            )
        val services = row(tile).copy(rowType = StreamingCollections.row)
        render(row(first), services, HomeRowLoadingState.Pending(StringStringProvider("Later")))
        layoutNow()
        val card = focused(first, 0)
        assertEquals(2, rowCount)
        val window = controller.get().window.decorView
        if (!window.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))) {
            // ViewRootImpl runs directional focus search after an unconsumed key.
            card.focusSearch(View.FOCUS_DOWN)?.requestFocus(View.FOCUS_DOWN)
        }
        window.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_DOWN))
        settle()
        focused(tile, 1)
        render(row(first), services, row(second))
        settle()
        focused(tile, 1)
    }

    @Test
    fun firstPopulatedRowIsClickableBeforeTheOtherRowsAttach() {
        render(empty, row(first), row(second))
        assertEquals(2, rowCount)
        layoutNow()
        val card = focused(first, 1)
        assertTrue(card.performClick())
        verify(exactly = 1) { navigation.navigateTo(first.destination()) }
        settle()
        assertEquals(3, rowCount)
        assertSame(card, focused(first, 1))
    }

    @Test
    fun moreRowsArrivingBeforeLayoutStillLeaveOneStripForTheFirstDraw() {
        render(row(first), HomeRowLoadingState.Pending(StringStringProvider("Loading")))
        render(row(first), row(second), row(first))
        assertEquals(1, rowCount)
        settle()
        assertEquals(3, rowCount)
        focused(first, 0)
    }

    @Test
    fun refreshBeforeLayoutSupersedesTheInitialFocusAndDeferredCards() {
        render(row(first), row(second), row(first))
        render(empty, row(second))
        settle()
        assertEquals(2, rowCount)
        assertTrue(focused(second, 1).performClick())
        verify(exactly = 1) { navigation.navigateTo(second.destination()) }
    }

    @Test
    fun emptyingTheFocusedRowMovesFocusAndClickToItsNeighbor() {
        render(row(first), row(second))
        settle()
        focused(first, 0)
        render(empty, row(second))
        settle()
        assertTrue(focused(second, 1).performClick())
        verify(exactly = 1) { navigation.navigateTo(second.destination()) }
    }

    @Test
    fun movingInTheDrawerBeforeLayoutPreventsALateInitialFocus() {
        render(row(first), row(second))
        assertTrue(other.requestFocus())
        settle()
        assertTrue(other.isFocused)
        assertEquals(2, rowCount)
    }

    @Test
    fun deliberateResetBeforeLayoutCanTakeFocusFromTheEntryButton() {
        render(row(first), row(second))
        rows.resetToTop(focusNow = true)
        settle()
        focused(first, 0)
    }

    @Test
    fun drawerMovementSupersedesEvenADeliberateResetWaitingForLayout() {
        render(row(first), row(second))
        rows.resetToTop(focusNow = true)
        assertTrue(other.requestFocus())
        settle()
        assertTrue(other.isFocused)
    }

    @Test
    fun leavingBeforeLayoutCancelsDeferredFocusAndBinding() {
        render(row(first), row(second))
        home.isTopScreen = false
        settle()
        assertTrue(entry.isFocused)
        assertEquals(1, rowCount)
    }

    @Test
    fun invalidatedSessionCannotAttachDeferredRows() {
        render(row(first), row(second))
        every { model.canShow(any()) } returns false
        settle()
        assertEquals(1, rowCount)
    }
}
