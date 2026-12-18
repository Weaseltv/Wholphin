package com.github.damontecres.wholphin.leanback.library

import android.app.Application
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import androidx.recyclerview.widget.RecyclerView
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.CollectionFolderFilter
import com.github.damontecres.wholphin.leanback.shell.DestinationFragment
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.leanback.widget.card.CardFrameView
import com.github.damontecres.wholphin.leanback.widget.card.CardImages
import com.github.damontecres.wholphin.leanback.widget.control.AppButton
import com.github.damontecres.wholphin.leanback.widget.control.ErrorView
import com.github.damontecres.wholphin.leanback.widget.control.LoadingPageView
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.AppThemeColors
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.ImageUrlService
import com.github.damontecres.wholphin.services.ShowOverviews
import com.github.damontecres.wholphin.services.showOverviews
import com.github.damontecres.wholphin.ui.components.CollectionFolderState
import com.github.damontecres.wholphin.ui.components.CollectionFolderViewActions
import com.github.damontecres.wholphin.ui.components.ViewOptionsPoster
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.util.DataLoadingState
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
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.ItemSortBy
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

/** Actual Collections toolbar, Leanback grid, pre-draw, focus and click handlers with a minimal screen host. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class CollectionFolderInteractionTest {
    private val originalTheme = AppTheme.theme
    private val parent =
        BaseItem(
            BaseItemDto(
                id = UUID.randomUUID(),
                type = BaseItemKind.COLLECTION_FOLDER,
                collectionType = CollectionType.BOXSETS,
                name = "Collections",
            ),
        )
    private val loading = CollectionFolderState(item = DataLoadingState.Success(parent), viewOptions = ViewOptionsPoster)
    private val first = collection("First")
    private val second = collection("Second")
    private val third = collection("Third")
    private var top = true
    private var position = 0
    private var clicked: UUID? = null
    private var clickedItem: BaseItem? = null
    private val viewActions = mockk<CollectionFolderViewActions>(relaxed = true)
    private lateinit var content: CollectionFolderContentView
    private lateinit var outside: View
    private lateinit var drawerOther: View

    private fun collection(name: String) =
        BaseItem(BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET, name = name, childCount = 5))

    @Before
    fun setUp() {
        AppTheme.update(AppThemeColors.WEASELTV)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setTheme(R.style.Theme_Wholphin)
        val images = mockk<ImageUrlService>(relaxed = true)
        val overviews = mockk<ShowOverviews>(relaxed = true)
        mockkObject(CardImages)
        every { CardImages.imageUrlService(any()) } returns images
        mockkStatic(::showOverviews)
        every { showOverviews(any()) } returns overviews

        val fragment = mockk<DestinationFragment>()
        every { fragment.pageStyle } returns PageStyle()
        every { fragment.preferences } returns UserPreferences(AppPreferences.getDefaultInstance(), null)
        every { fragment.viewLifecycleOwner } returns activity
        every { fragment.isResumed } returns true
        every { fragment.isTopScreen } answers { top }
        every { fragment.destination } returns Destination.MediaItem(parent)
        content =
            CollectionFolderContentView(
                context = activity,
                fragment = fragment,
                config =
                    CollectionFolderConfig(
                        itemId = parent.id.toString(),
                        initialFilter = CollectionFolderFilter(),
                        recursive = true,
                        sortOptions = listOf(ItemSortBy.SORT_NAME),
                        filterOptions = emptyList(),
                        defaultViewOptions = ViewOptionsPoster,
                    ),
                viewActions = viewActions,
                actions =
                    CollectionFolderActions(
                        onClickItem = { _, item ->
                            clicked = item.id
                            clickedItem = item
                        },
                        showContextMenu = { _, _, _ -> },
                        isContextMenuShowing = { false },
                        positionCallback = { _, index -> position = index },
                    ),
                errorViewModel = mockk(relaxed = true),
            )
        outside = View(activity).apply { isFocusable = true }
        drawerOther = View(activity).apply { isFocusable = true }
        activity.setContentView(
            FrameLayout(activity).apply {
                addView(content)
                addView(outside, FrameLayout.LayoutParams(48, 48))
                addView(drawerOther, FrameLayout.LayoutParams(48, 48))
            },
        )
        settle()
        assertTrue(outside.requestFocus())
    }

    @After
    fun tearDown() {
        AppTheme.update(originalTheme)
        unmockkStatic(::showOverviews)
        unmockkObject(CardImages)
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))

    private fun bind(vararg items: BaseItem) {
        content.bind(
            loading.copy(
                items = DataLoadingState.Success(items.toList()),
                backgroundLoading = LoadingState.Success,
                collectionGroups = if (items.isEmpty()) emptyList() else listOf("Sports"),
            ),
            position,
        )
    }

    /** The first visit's opening group: real cards, only the start of the list */
    private fun opening(vararg items: BaseItem) =
        loading.copy(
            items = DataLoadingState.Success(items.toList()),
            backgroundLoading = LoadingState.Loading,
            openingGroup = true,
        )

    private fun random(): AppButton =
        content.descendants.filterIsInstance<AppButton>().single {
            it.contentDescription == content.context.getString(R.string.sort_by_random)
        }

    private fun cards() =
        content.descendants
            .filterIsInstance<LibraryGridView>()
            .single()
            .grid

    /** The grid's "n / total" footer while shown */
    private fun totals(): List<String> =
        content.descendants
            .filterIsInstance<TextView>()
            .filter { it.isShown && TOTAL.matches(it.text) }
            .map { it.text.toString() }
            .toList()

    private fun windowTop(view: View): Int = IntArray(2).also(view::getLocationInWindow)[1]

    private fun assertClickable(
        item: BaseItem,
        index: Int,
    ): View {
        val card = requireNotNull(content.findFocus())
        assertTrue("Expected a card, got $card", card is CardFrameView)
        assertEquals(item.name, card.contentDescription)
        assertEquals(index, position)
        clicked = null
        assertTrue(card.performClick())
        assertEquals(item.id, clicked)
        return card
    }

    @Test
    fun loadingThenFirstEntryFocusesAClickableCardInsteadOfName() {
        content.bind(loading, 0)
        assertTrue(content.focusCollectionEntry(false, null))
        settle()
        bind(first, second)
        settle()
        assertClickable(first, 0)
    }

    @Test
    fun cachedRowsArrivingWithTheParentReplaceTheFocusedPageLoader() {
        content.bind(loading.copy(item = DataLoadingState.Loading), 0)
        settle()
        bind(first, second)
        settle()
        assertClickable(first, 0)
        assertTrue(content.descendants.none { it is LoadingPageView })
    }

    @Test
    fun movingToTheDrawerWhileWaitingForDataPreservesDrawerFocus() {
        content.bind(loading, 0)
        settle()
        // LoadingPageView(focusEnabled = false) does not steal focus before cards arrive.
        assertTrue(outside.isFocused)
        assertTrue(drawerOther.requestFocus())
        bind(first, second)
        settle()
        assertTrue(drawerOther.isFocused)
        assertTrue(content.descendants.none { it is LoadingPageView })
    }

    @Test
    fun movingToTheDrawerBetweenBindingAndLayoutCancelsTheHandoff() {
        content.bind(loading, 0)
        settle()
        bind(first, second)
        assertTrue(drawerOther.requestFocus())
        settle()
        assertTrue(drawerOther.isFocused)
        assertTrue(content.descendants.none { it is LoadingPageView })
    }

    @Test
    fun backTracksTheSelectedIdThenClampsToTheNearestCardAfterDeletion() {
        bind(first, second, third)
        settle()
        val old = assertClickable(first, 0)
        assertTrue(outside.requestFocus())
        bind(second, third, first)
        assertTrue(content.focusCollectionEntry(true, old))
        settle()
        val moved = assertClickable(first, 2)
        assertTrue(outside.requestFocus())
        bind(second, third)
        assertTrue(content.focusCollectionEntry(true, moved))
        settle()
        assertClickable(third, 1)
    }

    @Test
    fun measureOnlyAnEnabledClickableFrameWithARealVisibleTitle() {
        bind(first, second)
        settle()
        val frame = assertClickable(first, 0)
        val grid =
            content.descendants
                .filterIsInstance<LibraryGridView>()
                .single()
                .grid.grid
        assertFalse(grid.findViewHolderForAdapterPosition(0)!!.itemView.isFocusable)

        fun firstTitle(position: Int): String? = if (position == 0) first.headerTitle else null
        assertTrue(grid.hasSelectableCard(::firstTitle))
        assertFalse(grid.hasSelectableCard { if (it == 0) second.headerTitle else null })
        frame.contentDescription = second.headerTitle
        assertFalse(grid.hasSelectableCard(::firstTitle))
        frame.contentDescription = first.headerTitle
        assertFalse(grid.hasSelectableCard { null })
        content.alpha = 0f
        assertFalse(grid.hasSelectableCard(::firstTitle))
        content.alpha = 1f
        frame.alpha = 0f
        assertFalse(grid.hasSelectableCard(::firstTitle))
        frame.alpha = 1f
        frame.isClickable = false
        assertFalse(grid.hasSelectableCard(::firstTitle))
        frame.isClickable = true
        frame.isEnabled = false
        assertFalse(grid.hasSelectableCard(::firstTitle))
        frame.isEnabled = true
        frame.isFocusable = false
        assertFalse(grid.hasSelectableCard(::firstTitle))
        frame.isFocusable = true
        frame.visibility = View.INVISIBLE
        assertFalse(grid.hasSelectableCard(::firstTitle))
        assertTrue(grid.hasSelectableCard { if (it == 1) second.headerTitle else null })
        grid.visibility = View.GONE
        assertFalse(grid.hasSelectableCard(::firstTitle))
    }

    @Test
    fun drawerReturnKeepsAttachedCardsAndAcceptsOnlyTheSameOrder() {
        val page =
            loading.copy(
                items = DataLoadingState.Success(listOf(first, second)),
                backgroundLoading = LoadingState.Success,
            )
        content.bind(page, 0)
        settle()
        val original = assertClickable(first, 0)
        val grid =
            content.descendants
                .filterIsInstance<LibraryGridView>()
                .single()
                .grid.grid
        top = false
        assertTrue(outside.requestFocus())
        assertTrue(content.prepareMenuEntry(page))
        assertFalse(content.prepareMenuEntry(page.copy(items = DataLoadingState.Success(listOf(second, first)))))
        assertFalse(content.prepareMenuEntry(page.copy(items = DataLoadingState.Success(listOf(first)))))
        assertTrue(content.prepareMenuEntry(page))
        top = true
        content.bind(page, 0)
        assertFalse(grid.hasPendingAdapterUpdates())
        assertTrue(content.focusCollectionEntry(false, null))
        // Cached return focuses card 0 synchronously without waiting for a pre-draw pass.
        assertSame(original, content.findFocus())
        settle()
        assertSame(original, assertClickable(first, 0))

        top = false
        assertTrue(outside.requestFocus())
        assertTrue(content.prepareMenuEntry(page))
        val updated = first.copy(data = first.data.copy(childCount = 9))
        val counted = page.copy(items = DataLoadingState.Success(listOf(updated, second)))
        assertTrue(content.prepareMenuEntry(counted))
        top = true
        content.bind(counted, 0)
        assertTrue(content.focusCollectionEntry(false, null))
        settle()
        assertClickable(updated, 0)
        assertTrue(grid.findViewHolderForAdapterPosition(1)!!.itemView.requestFocus())
        settle()
        // Reopening from the drawer resets selectedPosition to 0 in place instead of rejecting reuse.
        top = false
        assertTrue(outside.requestFocus())
        assertTrue(content.prepareMenuEntry(counted))
        assertEquals(0, position)
        assertEquals(0, grid.selectedPosition)
        top = true
        content.bind(counted, 0)
        assertTrue(content.focusCollectionEntry(false, null))
        settle()
        assertClickable(updated, 0)

        // Switching to a group and reopening resets collectionGroup = null in place.
        val grouped =
            counted.copy(
                collectionGroups = listOf("Sports"),
                collectionGroup = "Sports",
                items = DataLoadingState.Success(listOf(second)),
            )
        content.bind(grouped, 0)
        settle()
        top = false
        assertTrue(outside.requestFocus())
        assertTrue(content.prepareMenuEntry(counted.copy(collectionGroups = listOf("Sports"), collectionGroup = null)))
        assertEquals(0, position)
        assertEquals(0, grid.selectedPosition)
    }

    @Test
    fun clickingACardStampsItsDestinationWhenApprovedAndSamePageStyleIsANoOp() {
        every { viewActions.stampDestination(any()) } answers {
            val dest = firstArg<Destination>()
            if (dest is Destination.MediaItem) {
                dest.stampOpening(7L, parent.id)
                true
            } else {
                false
            }
        }
        bind(first, second)
        settle()
        val original = assertClickable(first, 0)
        val stamped = clickedItem?.destinationOverride as? Destination.MediaItem
        assertEquals(7L, stamped?.openingEpoch)
        assertEquals(parent.id, stamped?.openingUserId)

        content.pageStyle = content.pageStyle
        settle()
        assertSame(original, content.findFocus())
    }

    @Test
    fun hidingBeforeTheFirstLayoutCancelsPendingFocusEvenWhenShownAgain() {
        bind(first, second)
        assertTrue(content.focusCollectionEntry(false, null))
        top = false
        content.cancelCollectionFocus()
        assertTrue(outside.requestFocus())
        top = true
        settle()
        assertTrue(outside.isFocused)
    }

    @Test
    fun emptyResultsFocusTheToolbarAndPreserveItsDeliberateSelection() {
        bind()
        settle()
        val sort = content.descendants.filterIsInstance<AppButton>().first()
        assertSame(sort, content.findFocus())
        assertTrue(outside.requestFocus())
        bind(first)
        assertTrue(content.focusCollectionEntry(true, sort))
        settle()
        assertSame(sort, content.findFocus())
    }

    @Test
    fun openingGroupCardsWorkAtOnceAndTheRestJoinsWithoutMovingTheFocusedCard() {
        content.bind(loading, 0)
        assertTrue(content.focusCollectionEntry(false, null))
        settle()
        content.bind(opening(first, second), 0)
        settle()
        val card = assertClickable(first, 0)

        // Only the start of the list: no total, letter jumps, Random or group shortcuts yet
        assertTrue(totals().isEmpty())
        assertEquals(View.GONE, cards().alphabet.visibility)
        assertFalse(cards().dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_S)))
        assertFalse(random().isActionEnabled)
        assertFalse(random().performClick())
        verify(exactly = 0) { viewActions.onClickRandom() }
        val reserved = content.descendants.filterIsInstance<QuickListButtonView>().toList()
        assertEquals(2, reserved.size)
        assertTrue(reserved.none { it.isShown || it.isFocusable })
        assertSame(card, assertClickable(first, 0))

        val adapter = requireNotNull(cards().grid.adapter)
        var resets = 0
        adapter.registerAdapterDataObserver(
            object : RecyclerView.AdapterDataObserver() {
                override fun onChanged() {
                    resets++
                }
            },
        )
        val cardTop = windowTop(card)
        content.bind(
            loading.copy(
                items = DataLoadingState.Success(listOf(first, second, third)),
                backgroundLoading = LoadingState.Success,
                collectionGroups = listOf("New & Trending", "Sports"),
            ),
            0,
        )
        settle()
        assertEquals(0, resets)
        assertEquals(3, adapter.itemCount)
        assertSame(card, content.findFocus())
        // The shortcuts took the reserved rows' place: the focused card did not move
        assertEquals(cardTop, windowTop(card))
        assertSame(card, assertClickable(first, 0))
        assertEquals(listOf("1 / 3"), totals())
        assertEquals(View.VISIBLE, cards().alphabet.visibility)
        assertTrue(random().isActionEnabled)
        val shortcuts = content.descendants.filterIsInstance<QuickListButtonView>().toList()
        assertEquals(3, shortcuts.size)
        assertTrue(shortcuts.all { it.isShown && it.isFocusable })
    }

    @Test
    fun anErrorAfterTheOpeningGroupLeavesNoCardsOrReservedRowsAndFocusesTheToolbar() {
        content.bind(opening(first, second), 0)
        settle()
        assertClickable(first, 0)
        content.bind(
            loading.copy(
                items = DataLoadingState.Error(IllegalStateException("offline")),
                backgroundLoading = LoadingState.Pending,
                openingGroup = true,
            ),
            0,
        )
        settle()
        assertTrue(content.descendants.none { it is LibraryGridView || it is QuickListButtonView })
        assertTrue(content.descendants.any { it is ErrorView })
        assertSame(content.descendants.filterIsInstance<AppButton>().first(), content.findFocus())
        assertFalse(random().isActionEnabled)
        assertTrue(totals().isEmpty())
    }

    private companion object {
        val TOTAL = Regex("""\S+ / \d+""")
    }
}
