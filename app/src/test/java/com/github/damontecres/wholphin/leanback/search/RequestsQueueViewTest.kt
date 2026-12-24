package com.github.damontecres.wholphin.leanback.search

import android.app.Application
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import androidx.recyclerview.widget.RecyclerView
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.api.seerr.model.MediaRequest
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.CancelResult
import com.github.damontecres.wholphin.services.RequestProgressState
import com.github.damontecres.wholphin.services.RequestStage
import com.github.damontecres.wholphin.services.RequestStageKind
import com.github.damontecres.wholphin.services.RequestStatusItem
import com.github.damontecres.wholphin.services.RequestStatusRepository
import com.github.damontecres.wholphin.services.RequestsState
import com.github.damontecres.wholphin.ui.discover.ActivityProgress
import com.github.damontecres.wholphin.ui.discover.ActivityRow
import com.github.damontecres.wholphin.ui.discover.ActivitySection
import com.github.damontecres.wholphin.ui.discover.DiscoverSearchViewModel
import com.github.damontecres.wholphin.ui.discover.RequestsQueueUiState
import com.github.damontecres.wholphin.ui.discover.SeerrRequestsViewModel
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.search.SearchResult
import com.github.damontecres.wholphin.util.WholphinDispatchers
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class RequestsQueueViewTest {
    private val oldDefault = WholphinDispatchers.Default
    private val activity =
        Robolectric
            .buildActivity(ComponentActivity::class.java)
            .setup()
            .get()
            .apply { setTheme(R.style.Theme_Wholphin) }

    @After
    fun tearDown() {
        WholphinDispatchers.Default = oldDefault
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun row(
        id: Int,
        section: ActivitySection,
        status: String,
        detail: String?,
    ) = ActivityRow(
        RequestStatusItem(
            MediaRequest(id = id, status = 2, type = "movie"),
            RequestStage(RequestStageKind.CHECKING, status),
        ),
        section,
        status,
        detail,
        ActivityProgress.Note("Note $id", emphasized = false),
        watchable = section == ActivitySection.READY,
    )

    private fun queue(vararg rows: ActivityRow) =
        RequestsQueueView(activity, mockk(relaxed = true), null, canTakeFocus = { false }).apply {
            setQueueVisible(true)
            setQueueState(
                RequestsQueueUiState(
                    scope = "scope",
                    rows = rows.toList(),
                    connected = true,
                    syncComplete = true,
                    hasSyncedOnce = true,
                ),
            )
        }

    private fun View.visibleTexts() =
        (this as ViewGroup)
            .descendants
            .filterIsInstance<TextView>()
            .filter { it.visibility == View.VISIBLE }
            .map { it.text.toString() }
            .toList()

    @Test
    fun aRecycledRowNeverKeepsAnotherRequestsExplanation() {
        val why = "No release found yet. It will be added automatically when one appears."
        val queue =
            queue(
                row(1, ActivitySection.WAITING, "No release yet", why),
                row(2, ActivitySection.READY, "Ready to watch", null),
            )
        val list = queue.descendants.filterIsInstance<RecyclerView>().single()

        @Suppress("UNCHECKED_CAST")
        val adapter = list.adapter as RecyclerView.Adapter<RecyclerView.ViewHolder>
        val holder = adapter.createViewHolder(list, 0)
        adapter.bindViewHolder(holder, 0)
        assertTrue(why in holder.itemView.visibleTexts())
        adapter.onViewRecycled(holder)
        adapter.bindViewHolder(holder, 1)
        assertTrue("Ready to watch" in holder.itemView.visibleTexts())
        assertFalse(why in holder.itemView.visibleTexts())
        // A new row without an explanation has no empty line pushing its status off centre
        val fresh = adapter.createViewHolder(list, 0)
        adapter.bindViewHolder(fresh, 1)
        assertFalse("" in fresh.itemView.visibleTexts())
    }

    @Test
    fun columnsLineUpWithTheirHeadingsInBothReadingDirections() {
        val lefts = mutableListOf<Int>()
        for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
            val queue = queue(row(1, ActivitySection.WAITING, "Not out yet", "No release date yet."))
            queue.layoutDirection = direction
            activity.setContentView(queue)
            settle()

            fun bounds(text: String): Rect {
                val view =
                    queue.descendants
                        .filterIsInstance<TextView>()
                        .first { it.isShown && it.text.toString() == text }
                return Rect(0, 0, view.width, view.height).also { queue.offsetDescendantRectToMyCoords(view, it) }
            }

            fun start(rect: Rect) = if (direction == View.LAYOUT_DIRECTION_RTL) rect.right else rect.left
            for ((heading, value) in listOf("TYPE" to "Movie", "STATUS" to "Not out yet", "PROGRESS" to "Note 1")) {
                assertEquals(heading, start(bounds(heading)).toFloat(), start(bounds(value)).toFloat(), 3f)
            }
            lefts += bounds("Movie").left
        }
        assertNotEquals(lefts[0], lefts[1])
    }

    @Test
    fun reopeningTheKeptPageDropsTheOldFailureAndRestartsTheClock() {
        WholphinDispatchers.Default = WholphinDispatchers.Main
        val searches = mockk<DiscoverSearchViewModel>(relaxed = true)
        every { searches.currentQuery } returns ""
        every { searches.seerrResults } returns MutableStateFlow<SearchResult>(SearchResult.NoQuery)
        every { searches.userPreferencesService.flow } returns flowOf(UserPreferences(AppPreferences.getDefaultInstance(), null))
        val repository = mockk<RequestStatusRepository>(relaxed = true)
        every { repository.state } returns MutableStateFlow(RequestsState(connected = true))
        every { repository.progress.state } returns MutableStateFlow(RequestProgressState())
        coEvery { repository.cancel(1) } returns CancelResult.FAILED
        val requests = SeerrRequestsViewModel(activity, repository, mockk(relaxed = true))
        val clock = ReflectionHelpers.getField<MutableStateFlow<Instant>>(requests, "clockFlow")

        val screen = spyk(DiscoverFragment())
        every { screen.requireContext() } returns activity
        every { screen.viewLifecycleOwner } returns activity
        ReflectionHelpers.setField(screen, "searchViewModel\$delegate", lazyOf(searches))
        ReflectionHelpers.setField(screen, "requestsViewModel\$delegate", lazyOf(requests))
        ReflectionHelpers.setField(screen, "voice", VoiceSearch(screen, searches.voiceInputManager) {})
        ReflectionHelpers.setField(screen, "started", true)
        screen.destinationOrNull = Destination.Discover()
        screen.isTopScreen = true
        val root = screen.onCreateView(activity.layoutInflater, null, null)
        every { screen.view } returns root
        activity.setContentView(root)
        screen.onViewCreated(root, null)
        settle()

        val failure = "Couldn't cancel this request. Please try again."
        requests.cancel(1)
        settle()
        assertTrue(failure in root.visibleTexts())

        screen.onKeptFromMenu()
        clock.value = Instant.EPOCH
        settle()
        // Shown again: right already in the first frame, before any collector runs
        screen.onHiddenChanged(false)
        assertFalse(failure in root.visibleTexts())
        assertNotEquals(Instant.EPOCH, clock.value)
        settle()
        assertFalse(failure in root.visibleTexts())
    }
}
