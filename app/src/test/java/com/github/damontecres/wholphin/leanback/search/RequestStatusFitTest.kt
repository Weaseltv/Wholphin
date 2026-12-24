package com.github.damontecres.wholphin.leanback.search

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.children
import androidx.core.view.descendants
import androidx.core.view.isVisible
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.api.seerr.model.MediaInfo
import com.github.damontecres.wholphin.api.seerr.model.MediaRequest
import com.github.damontecres.wholphin.api.seerr.model.SeasonRequest
import com.github.damontecres.wholphin.api.seerr.model.User
import com.github.damontecres.wholphin.data.model.ApprovedHomeLayout
import com.github.damontecres.wholphin.data.model.DiscoverItem
import com.github.damontecres.wholphin.data.model.SeerrAvailability
import com.github.damontecres.wholphin.data.model.SeerrItemType
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.leanback.widget.card.DiscoverItemCardView
import com.github.damontecres.wholphin.preferences.AppThemeColors
import com.github.damontecres.wholphin.services.ProgressEpisodes
import com.github.damontecres.wholphin.services.ProgressSchedule
import com.github.damontecres.wholphin.services.ProgressScheduleEpisode
import com.github.damontecres.wholphin.services.ProgressSeason
import com.github.damontecres.wholphin.services.RequestProgressRecord
import com.github.damontecres.wholphin.services.RequestProgressState
import com.github.damontecres.wholphin.services.RequestStage
import com.github.damontecres.wholphin.services.RequestStageKind
import com.github.damontecres.wholphin.services.RequestStatusItem
import com.github.damontecres.wholphin.services.RequestsState
import com.github.damontecres.wholphin.services.TitleProgress
import com.github.damontecres.wholphin.ui.discover.RequestsQueueUiState
import com.github.damontecres.wholphin.ui.discover.activityRow
import com.github.damontecres.wholphin.ui.discover.status
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** The release wording at the size a TV shows it, with the app's fonts: nothing is cut off */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RequestStatusFitTest {
    private val originalTheme = AppTheme.theme
    private val clock = Instant.parse("2026-12-24T17:00:00Z")
    private val today = LocalDate.of(2026, 12, 24)
    private lateinit var activity: Activity

    @Before
    fun setup() {
        AppTheme.update(AppThemeColors.WEASELTV)
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.Theme_Wholphin)
    }

    @After
    fun cleanup() {
        AppTheme.update(originalTheme)
    }

    private fun title(
        id: Int,
        name: String,
        type: String,
    ) = DiscoverItem(
        id = id,
        type = SeerrItemType.fromString(type),
        title = name,
        subtitle = null,
        overview = null,
        availability = SeerrAvailability.PROCESSING,
        releaseDate = LocalDate.of(2027, 1, 6),
        posterUrl = null,
        backDropUrl = null,
        logoUrl = null,
        jellyfinItemId = null,
    )

    private fun request(
        id: Int,
        name: String,
        type: String,
    ) = RequestStatusItem(
        MediaRequest(
            id = id,
            status = 2,
            type = type,
            requestedBy = User(id = 7),
            media = MediaInfo(tmdbId = id),
            seasons = listOf(SeasonRequest(seasonNumber = 1)).takeIf { type == "tv" },
        ),
        RequestStage(RequestStageKind.WAITING_LIBRARY, "Request accepted"),
        title(id, name, type),
        availabilityDate = null,
    )

    private fun waiting(
        row: RequestStatusItem,
        releaseDate: String? = null,
        next: Triple<String, Int, Int>? = null,
        detail: String = "not_released_yet",
    ) = RequestProgressRecord(
        requestId = row.request.id,
        mediaType = row.request.type!!,
        tmdbId = row.request.id,
        is4k = false,
        seasons = listOf(ProgressSeason(1, "none")).takeIf { row.request.type == "tv" }.orEmpty(),
        availability = "none",
        stage = "waiting",
        detail = detail,
        schedule = next?.let { (airs, season, episode) -> ProgressSchedule(airs, ProgressScheduleEpisode(season, episode)) },
        releaseDate = releaseDate,
        observedAt = clock.toString(),
        updatedAt = clock.toString(),
    )

    /** Lay [view] out at [widthDp] and check that every text in it is whole */
    private fun assertNothingCut(
        view: View,
        widthDp: Int,
        heightDp: Int,
    ) {
        val density = activity.resources.displayMetrics.density
        val box = FrameLayout(activity)
        box.setBackgroundColor(0xFF05060A.toInt())
        box.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        activity.setContentView(box, ViewGroup.LayoutParams((widthDp * density).toInt(), (heightDp * density).toInt()))
        shadowOf(Looper.getMainLooper()).idle()
        box.measure(
            MeasureSpec.makeMeasureSpec((widthDp * density).toInt(), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec((heightDp * density).toInt(), MeasureSpec.EXACTLY),
        )
        box.layout(0, 0, box.measuredWidth, box.measuredHeight)
        val texts =
            box.descendants
                .filterIsInstance<TextView>()
                .filter { it.isShown && it.text.isNotEmpty() }
                .toList()
        assertTrue(texts.isNotEmpty())
        val cut =
            texts
                .filter {
                    val last = it.layout.lineCount - 1
                    it.layout.getEllipsisCount(last) > 0 || it.layout.getLineEnd(last) < it.text.length
                }.map { it.text.toString() }
        assertEquals(emptyList<String>(), cut)
    }

    @Test
    fun everyWaitingRowShowsItsWholeText() {
        val movie = request(1, "The Lord of the Rings: The Hunt for Gollum", "movie")
        val show = request(2, "The Rookie: North", "tv")
        val premiere = Triple("2027-01-07T02:00:00Z", 1, 1)
        val records =
            listOf(
                movie to waiting(movie, "2027-12-15"),
                show to waiting(show, next = premiere),
                show to waiting(show, next = Triple("2027-09-25T00:00:00Z", 10, 1)),
                show to waiting(show, next = Triple("2027-09-25T00:00:00Z", 1, 14)),
                movie to waiting(movie),
                movie to waiting(movie, detail = "no_release_found_yet"),
            )
        for (stale in listOf(false, true)) {
            val rows =
                records.mapIndexed { index, (row, live) ->
                    val ownId = row.copy(request = row.request.copy(id = index + 1))
                    activityRow(ownId, live, stale, clock, { error("Unexpected air time") }, ZoneId.of("America/New_York"))
                }
            val queue = RequestsQueueView(activity, mockk(relaxed = true), null, canTakeFocus = { false })
            queue.setQueueVisible(true)
            queue.setQueueState(RequestsQueueUiState("scope", rows, connected = true, syncComplete = true, hasSyncedOnce = true))
            // The page's width: 960dp less the side menu (96), the end margin (8) and the queue's own sides (16 + 16)
            assertNothingCut(queue, 824, 540)
        }
    }

    @Test
    fun everyPosterBadgeShowsItsWholeText() {
        val style = PageStyle(posterCountAppearance = ApprovedHomeLayout.CARD_APPEARANCE)
        val movie = TitleProgress("movie", 1090869, true, "waiting", "not_released_yet", "2027-12-15")
        val show = movie.copy(type = "tv", releaseDate = "2027-01-06")
        val airing = ProgressEpisodes(total = 28, imported = 28)
        val titles =
            listOf(movie, show, show.copy(episodes = airing), show.copy(releaseDate = null, episodes = airing))
                .flatMap { listOf(it, it.copy(stale = true)) }
        titles.forEach { progress ->
            val card = DiscoverItemCardView(activity)
            card.bind(title(1, "The Hunt for Gollum", progress.type), style)
            card.showStatus(progress.status(today)!!.badge)
            assertNothingCut(card, 131, 240)
        }
    }

    @Test
    fun anOwnRequestsButtonSaysTheSameAsItsRow() {
        val show = request(2, "The Rookie: North", "tv")
        val live = waiting(show, next = Triple(Instant.now().plusSeconds(400L * 86_400).toString(), 1, 1))
        val row = activityRow(show, live, false, Instant.now(), { error("Unexpected air time") })
        val buttons = DiscoverButtonsRow(activity, mockk(relaxed = true))
        buttons.bind(
            DiscoverButtonsState(2, "tv", SeerrAvailability.PROCESSING, canRequest = true, canCancel = true, trailers = emptyList()),
        )
        val state = RequestsState(items = listOf(show))
        buttons.setRequests(state, null)
        assertEquals("Request accepted", buttons.first.contentDescription)
        buttons.setRequests(state, RequestProgressState(seerrUserId = 7, records = mapOf(2 to live)))
        assertTrue(row.status, row.status.startsWith("Premieres "))
        assertEquals(row.status, buttons.first.contentDescription)
        assertNothingCut(buttons, 824, 80)
    }

    @Test
    fun aBlockedButtonFitsBesideTheOthers() {
        val movie = TitleProgress("movie", 1, true, "waiting", "not_released_yet", "2027-12-15")
        val show = movie.copy(type = "tv", releaseDate = "2027-01-13")
        // The page is 856dp wide beside the side menu; the movie page has 32dp more at each side
        val undated = show.copy(releaseDate = null, episodes = ProgressEpisodes(total = 10, imported = 10))
        val airing = undated.copy(releaseDate = "2027-09-30")
        for ((progress, width) in listOf(movie to 792, show to 856, airing to 856, undated to 856)) {
            val buttons = DiscoverButtonsRow(activity, mockk(relaxed = true))
            val state = DiscoverButtonsState(1, progress.type, SeerrAvailability.PROCESSING, true, false, emptyList())
            buttons.bind(state)
            val status = progress.status(today)!!
            buttons.setTitleStatus(status)
            assertEquals(status.button, buttons.first.contentDescription)
            assertNothingCut(buttons, width, 80)
            val last = buttons.children.last { it.isVisible }
            val end = buttons.width - buttons.paddingEnd
            assertTrue("${progress.type}: ${last.right} past $end", last.right <= end)
            val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            for (button in buttons.children.filter { it.isVisible }) {
                val width = button.width
                button.measure(natural, natural)
                assertTrue("squeezed: ${button.contentDescription}", width >= button.measuredWidth)
            }
        }
    }
}
