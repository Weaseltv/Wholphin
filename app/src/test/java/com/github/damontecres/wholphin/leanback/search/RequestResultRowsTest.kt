package com.github.damontecres.wholphin.leanback.search

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.DiscoverItem
import com.github.damontecres.wholphin.data.model.SeerrAvailability
import com.github.damontecres.wholphin.data.model.SeerrItemType
import com.github.damontecres.wholphin.leanback.shell.DestinationFragment
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.widget.card.CardRowView
import com.github.damontecres.wholphin.leanback.widget.card.DiscoverItemCardView
import com.github.damontecres.wholphin.leanback.widget.card.PlaceholderRowView
import com.github.damontecres.wholphin.preferences.AppThemeColors
import com.github.damontecres.wholphin.ui.search.SearchResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class RequestResultRowsTest {
    private val originalTheme = AppTheme.theme
    private val screen = object : DestinationFragment() {}
    private val movie =
        DiscoverItem(
            id = 1,
            type = SeerrItemType.MOVIE,
            title = "Movie",
            subtitle = null,
            overview = null,
            availability = SeerrAvailability.PROCESSING,
            releaseDate = null,
            posterUrl = null,
            backDropUrl = null,
            logoUrl = null,
            jellyfinItemId = null,
        )
    private val series = movie.copy(id = 2, type = SeerrItemType.TV, title = "Series")
    private val clicks = mutableListOf<Pair<Int, DiscoverItem>>()
    private var firstRowFocused: Boolean? = null
    private lateinit var controls: View
    private lateinit var list: PageRowsView
    private lateinit var results: RequestResultRows

    @Before
    fun setup() {
        AppTheme.update(AppThemeColors.WEASELTV)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.Theme_Wholphin)
        controls = View(activity).apply { isFocusable = true }
        list = PageRowsView(activity)
        results =
            RequestResultRows(
                screen,
                list,
                onClick = { index, item -> clicks += index to item },
                onRowFocus = { firstRowFocused = it },
            )
        activity.setContentView(
            FrameLayout(activity).apply {
                addView(list)
                addView(controls, 40, 40)
            },
        )
        settle()
        assertTrue(controls.requestFocus())
    }

    @After
    fun cleanup() {
        AppTheme.update(originalTheme)
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))

    private fun show(vararg items: DiscoverItem) {
        list.setRows(results.bind(SearchResult.SuccessSeerr(items.toList()), "query"))
        settle()
    }

    private fun CardRowView.card(position: Int) =
        requireNotNull(strip.findViewHolderForAdapterPosition(position)).itemView as DiscoverItemCardView

    // An eagerly constructed but detached grid is invisible in the hierarchy. Inspect without calling the getter.
    private fun hasCards(name: String): Boolean {
        val row = ReflectionHelpers.getField<Any>(results, name)
        return ReflectionHelpers.getField<Lazy<*>>(row, "cards\$delegate").isInitialized()
    }

    @Test
    fun queueAndLibraryOnlySearchSkipBothGridsEvenWhenThePageIsRestyled() {
        assertTrue(results.bind(SearchResult.NoQuery, "").isEmpty())
        assertTrue(results.bind(SearchResult.SuccessSeerr(emptyList()), "query", standalone = false).isEmpty())
        results.restyle()
        results.startOver()
        assertFalse(results.focusFirst())
        assertFalse(results.onBackPressed())
        assertFalse(ReflectionHelpers.getField<Lazy<*>>(results, "placeholder\$delegate").isInitialized())

        list.setRows(results.bind(SearchResult.Searching, "query"))
        settle()
        val message = list.rows.single() as PlaceholderRowView
        assertEquals(list.context.getString(R.string.searching), message.messageView.text.toString())
        assertFalse(message.hasFocusable())
        assertFalse(results.focusFirst())
        assertFalse(hasCards("movies"))
        assertFalse(hasCards("series"))
    }

    @Test
    fun moviesAloneHandleBackWithoutConstructingSeries() {
        show(movie, movie.copy(id = 3, title = "Next movie"))
        checkSingleRowBack()
        assertFalse(hasCards("series"))
    }

    @Test
    fun seriesAloneHandleBackWithoutConstructingMovies() {
        show(series, series.copy(id = 3, title = "Next series"))
        checkSingleRowBack()
        assertFalse(hasCards("movies"))
    }

    private fun checkSingleRowBack() {
        val row = list.rows.single() as CardRowView
        assertTrue(controls.requestFocus())
        assertFalse(results.onBackPressed())
        assertTrue(results.focusFirst())
        settle()
        assertSame(row.card(0).frame, list.findFocus())
        firstRowFocused = null
        assertTrue(row.card(1).frame.requestFocus())
        settle()
        assertEquals(1, row.selectedIndex)
        assertEquals(true, firstRowFocused)
        assertTrue(results.onBackPressed())
        settle()
        assertEquals(0, row.selectedIndex)
        assertSame(row.card(0).frame, list.findFocus())
        assertFalse(results.onBackPressed())
    }

    @Test
    fun removingMoviesPromotesSeriesAndReturningMoviesUseTheNewStyleAndStatus() {
        val next = series.copy(id = 3, title = "Next series")
        show(series, movie, next, movie.copy(id = 5, title = "Second movie"))
        val films = list.rows.first() as CardRowView
        val shows = list.rows.last() as CardRowView
        assertNotNull(films.card(0).onPosterVisibility)
        assertTrue(shows.card(0).frame.requestFocus())
        settle()
        assertEquals(false, firstRowFocused)
        assertTrue(results.onBackPressed())
        settle()
        assertSame(films.card(0).frame, list.findFocus())

        list.setRows(results.bind(SearchResult.SuccessSeerr(listOf(series, next)), "query"))
        // The outgoing movie can still hold focus until Leanback lays out the replacement rows.
        assertFalse(results.onBackPressed())
        settle()
        assertEquals(0, films.strip.adapter!!.itemCount)
        assertSame(shows, list.rows.single())
        assertEquals(
            list.context.getString(R.string.request_series).uppercase(),
            shows.titleView.titleView.text
                .toString(),
        )
        checkSingleRowBack()

        val appearance = screen.pageStyle.homeCardAppearance.copy(focusScalePercent = 113)
        screen.pageStyle = screen.pageStyle.copy(homeCardAppearance = appearance)
        results.restyle()
        settle()
        assertEquals(appearance, shows.strip.focusAppearance)
        val replacement = movie.copy(id = 4, title = "Replacement", availability = SeerrAvailability.AVAILABLE)
        show(replacement)
        assertSame(films, list.rows.single())
        assertEquals(0, shows.strip.adapter!!.itemCount)
        assertEquals(
            list.context.getString(R.string.request_movies).uppercase(),
            films.titleView.titleView.text
                .toString(),
        )
        assertTrue(films.titleView.countView.isShown)
        assertEquals(
            "1",
            films.titleView.countView.text
                .toString(),
        )
        assertEquals(appearance, films.strip.focusAppearance)
        assertTrue(results.focusFirst())
        settle()
        val card = films.card(0)
        assertSame(card.frame, list.findFocus())
        assertEquals(1.13f, card.frame.look.focusedScale, .001f)
        assertEquals(
            replacement.title,
            card.caption.title.text
                .toString(),
        )
        assertEquals("Replacement, " + list.context.getString(R.string.request_available), card.frame.contentDescription)
        assertNull(card.onPosterVisibility)
        assertTrue(card.frame.performClick())
        assertEquals(0 to replacement, clicks.single())
    }
}
