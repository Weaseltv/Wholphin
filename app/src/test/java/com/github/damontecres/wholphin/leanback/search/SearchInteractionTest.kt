package com.github.damontecres.wholphin.leanback.search

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import androidx.core.widget.doAfterTextChanged
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.widget.card.CardFrameView
import com.github.damontecres.wholphin.leanback.widget.card.CardGridView
import com.github.damontecres.wholphin.leanback.widget.card.CardImages
import com.github.damontecres.wholphin.leanback.widget.card.PlaceholderRowView
import com.github.damontecres.wholphin.leanback.widget.control.SearchEditTextBox
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.AppThemeColors
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.preferences.updateSearchPreferences
import com.github.damontecres.wholphin.services.ImageUrlService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.ui.data.RowColumn
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.search.SearchResult
import com.github.damontecres.wholphin.ui.search.SearchState
import com.github.damontecres.wholphin.ui.search.SearchViewModel
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import java.util.UUID

/** Drive Search's own collectors, IME submit, selection and click handlers with progressively arriving results. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class SearchInteractionTest {
    private val originalTheme = AppTheme.theme
    private val types = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES)
    private val state = MutableStateFlow(SearchState(possibleSearchableTypes = types, includedSearchableTypes = types))
    private val position = MutableStateFlow(RowColumn(0, 0))
    private val movie = title("Example Movie", BaseItemKind.MOVIE)
    private val first = title("Example Series", BaseItemKind.SERIES)
    private val second = title("Example Two", BaseItemKind.SERIES)
    private val updated = second.copy(data = second.data.copy(name = "Example Two (2026)"))
    private lateinit var root: ViewGroup
    private lateinit var field: SearchEditTextBox
    private lateinit var model: SearchViewModel
    private var opened: Destination? = null

    private fun title(
        name: String,
        type: BaseItemKind,
    ) = BaseItem(BaseItemDto(id = UUID.randomUUID(), type = type, name = name))

    private fun open(combined: Boolean) {
        AppTheme.update(AppThemeColors.WEASELTV)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setTheme(R.style.Theme_Wholphin)
        val images = mockk<ImageUrlService>(relaxed = true)
        mockkObject(CardImages)
        every { CardImages.imageUrlService(any()) } returns images
        val preferences = AppPreferences.getDefaultInstance().updateSearchPreferences { combinedSearchResults = combined }
        val navigation = mockk<NavigationManager>()
        every { navigation.navigateTo(any()) } answers { opened = firstArg() }
        model = mockk(relaxed = true)
        every { model.navigationManager } returns navigation
        every { model.position } returns position
        every { model.state } returns state
        every { model.seerrActive } returns MutableStateFlow(false)
        every { model.userPreferencesService.flow } returns flowOf(UserPreferences(preferences, null))
        every { model.isCurrent(any()) } answers { firstArg<Long>() == state.value.edit }

        // Supply the dependencies normally provided by Hilt and the fragment host.
        val fragment = spyk(SearchFragment())
        every { fragment.requireContext() } returns activity
        every { fragment.viewLifecycleOwner } returns activity
        ReflectionHelpers.setField(fragment, "viewModel\$delegate", lazyOf(model))
        ReflectionHelpers.setField(fragment, "voice", VoiceSearch(fragment, model.voiceInputManager) {})
        fragment.isTopScreen = true
        root = fragment.onCreateView(activity.layoutInflater, null, null) as ViewGroup
        every { fragment.view } returns root
        activity.setContentView(root)
        fragment.onViewCreated(root, null)
        // A hidden tab once posted scroll retries forever. Bound the check before changing focus drains the queue.
        val main = shadowOf(Looper.getMainLooper())
        for (step in 1..1_000) {
            if (main.isIdle) break
            main.runOneTask()
        }
        assertTrue("Search never let the UI idle", main.isIdle)
        controller.windowFocusChanged(true)
        settle()
        fragment.onScreenFocus(restoring = false)
        field = root.findViewById(R.id.lb_search_field)
        assertTrue(field.editText.isFocused)
    }

    private fun submit(combined: Boolean) {
        open(combined)
        field.text = "example"
        field.editText.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
    }

    @After
    fun tearDown() {
        unmockkObject(CardImages)
        AppTheme.update(originalTheme)
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))

    private fun focus(item: BaseItem) {
        val frame = root.descendants.filterIsInstance<CardFrameView>().single { it.contentDescription == item.name }
        assertTrue(frame.requestFocus())
        settle()
    }

    private fun assertClickable(
        item: BaseItem,
        index: Int,
    ) {
        val frame = requireNotNull(root.findFocus())
        assertTrue("Expected a focused title, found $frame", frame is CardFrameView && frame.isShown)
        assertEquals(item.name, frame.contentDescription)
        opened = null
        assertTrue(frame.performClick())
        assertEquals(item.destination(), opened)
        assertEquals(index, position.value.column)
    }

    @Test
    fun unchangedSearchingRowKeepsItsTextWhenAnotherTypePublishes() {
        assumeTrue(PerfFeatures.search)
        submit(combined = false)
        val searching = types.associateWith { SearchResult.Searching }
        state.value = state.value.copy(edit = 1, results = searching)
        settle()
        val list = root.findViewById<PageRowsView>(R.id.lb_search_results)
        val shows = list.rows[1] as ViewGroup
        val message =
            shows.descendants
                .filterIsInstance<PlaceholderRowView>()
                .single()
                .messageView
        var changes = 0
        message.doAfterTextChanged { changes++ }
        state.value = state.value.copy(results = searching + (BaseItemKind.MOVIE to SearchResult.Success(listOf(movie))))
        settle()
        assertEquals(0, changes)
        assertTrue(message.isShown)
        assertClickable(movie, 0)
        state.value =
            state.value.copy(results = state.value.results + (BaseItemKind.SERIES to SearchResult.Error(Exception("Unavailable"))))
        settle()
        assertEquals("Unavailable", message.text.toString())
        assertTrue(changes > 0)
        assertClickable(movie, 0)
    }

    @Test
    fun matchesWithoutTheServersOwnOfferRetryAndKeepTheirFocus() {
        assumeTrue(PerfFeatures.search)
        submit(combined = true)
        val retry = root.findViewById<View>(R.id.lb_search_retry)
        state.value = state.value.copy(edit = 1, combinedResults = SearchResult.Success(listOf(first)))
        settle()
        assertFalse(retry.isShown)
        assertClickable(first, 0)
        state.value = state.value.copy(combinedResults = SearchResult.Success(listOf(first), incomplete = true))
        settle()
        assertTrue(retry.isShown)
        assertClickable(first, 0)

        assertTrue(retry.requestFocus())
        assertTrue(retry.performClick())
        verify(exactly = 1) { model.retryFailed() }
        state.value = state.value.copy(combinedResults = SearchResult.Searching)
        settle()
        assertFalse(retry.isShown)
        assertTrue(field.editText.isFocused)
    }

    @Test
    fun earlierRowAndLateRankingKeepTheChosenSeriesClickable() {
        submit(combined = false)
        val waiting = SearchResult.Success(emptyList(), awaitingIndex = true)
        val shows = SearchResult.Success(listOf(first, second))

        fun show(
            movies: SearchResult,
            series: SearchResult,
        ) {
            state.value = state.value.copy(edit = 1, results = mapOf(BaseItemKind.MOVIE to movies, BaseItemKind.SERIES to series))
            settle()
        }
        show(waiting, shows)
        assertClickable(first, 0)
        focus(second)
        val movies = SearchResult.Success(listOf(movie))
        show(movies, shows)
        assertEquals(1, root.findViewById<PageRowsView>(R.id.lb_search_results).selectedPosition)
        assertClickable(second, 1)
        show(movies, SearchResult.Success(listOf(updated, first)))
        assertClickable(updated, 0)
    }

    @Test
    fun combinedRankingFollowsTheChosenIdAcrossInPlaceAndLargerLists() {
        submit(combined = true)

        fun show(vararg items: BaseItem) {
            state.value = state.value.copy(edit = 1, combinedResults = SearchResult.Success(items.toList()))
            settle()
        }
        show(first, second)
        assertClickable(first, 0)
        focus(second)
        show(updated, first)
        assertClickable(updated, 0)
        show(movie, updated, first)
        assertClickable(updated, 1)
    }

    @Test
    fun aNewCombinedSearchCountsFromTheFirstCardAgain() {
        assumeTrue(PerfFeatures.search)
        submit(combined = true)
        state.value = state.value.copy(edit = 1, combinedResults = SearchResult.Success(listOf(first, second)))
        settle()
        focus(second)
        val grid = root.descendants.filterIsInstance<CardGridView>().single()
        assertEquals(1, grid.selectedIndex)
        assertTrue(field.editText.requestFocus())
        state.value = state.value.copy(edit = 2, combinedResults = SearchResult.Success(listOf(movie, first, second)))
        settle()
        assertTrue(field.editText.isFocused)
        assertEquals(0, grid.selectedIndex)
        assertTrue(grid.descendants.filterIsInstance<TextView>().any { it.isShown && it.text.toString() == "1 / 3" })
    }

    @Test
    fun onlyAReplacedOrPastedQueryAsksForTheShorterPause() {
        assumeTrue(PerfFeatures.search)
        open(combined = false)
        // Accessibility ACTION_SET_TEXT, as the Shield benchmark types
        field.text = "Jaws"
        settle()
        coVerify(exactly = 1) { model.typed("Jaws", false, true, any()) }
        field.editText.append("e")
        settle()
        coVerify(exactly = 1) { model.typed("Jawse", false, false, any()) }
        // A remote that empties the field before writing each key is still typing one key
        field.text = ""
        field.text = "Jawsem"
        settle()
        coVerify(exactly = 1) { model.typed("Jawsem", false, false, any()) }
        // A paste after the member cleared the field
        field.text = ""
        settle()
        field.text = "Shrek"
        settle()
        coVerify(exactly = 1) { model.typed("Shrek", false, true, any()) }
    }

    @Test
    fun movingBackToTheFieldBeforeCombinedLayoutCancelsThePendingCardFocus() {
        submit(combined = true)
        state.value = state.value.copy(edit = 1, combinedResults = SearchResult.Success(listOf(first)))
        settle()
        assertClickable(first, 0)
        val grid =
            root.descendants
                .filterIsInstance<CardGridView>()
                .single()
                .grid
        state.value = state.value.copy(combinedResults = SearchResult.Success(listOf(movie, first)))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, grid.adapter!!.itemCount)
        assertTrue(field.editText.requestFocus())
        settle()
        assertTrue(field.editText.isFocused)
    }
}
