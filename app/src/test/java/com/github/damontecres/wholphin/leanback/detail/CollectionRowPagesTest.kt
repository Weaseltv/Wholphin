package com.github.damontecres.wholphin.leanback.detail

import android.app.Application
import android.view.ViewGroup
import androidx.core.view.descendants
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.leanback.PageTestActivity
import com.github.damontecres.wholphin.leanback.widget.card.BannerCardView
import com.github.damontecres.wholphin.leanback.widget.card.CardRowView
import com.github.damontecres.wholphin.leanback.widget.dialog.ContextMenuDialog
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.test.movie
import com.github.damontecres.wholphin.ui.components.ContextMenu
import com.github.damontecres.wholphin.ui.detail.collection.CollectionState
import com.github.damontecres.wholphin.ui.detail.collection.CollectionViewModel
import com.github.damontecres.wholphin.ui.detail.collection.CollectionViewOptions
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.successQueryResult
import com.github.damontecres.wholphin.ui.util.StringStringProvider
import com.github.damontecres.wholphin.util.ApiRequestPager
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/** The real collection page with one row per type: the titles past the first page the server answered with */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
class CollectionRowPagesTest {
    private val dispatcher = StandardTestDispatcher()
    private val collection = BaseItem(BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET, name = "Collection"))
    private val opened = mutableListOf<Destination>()
    private val menus = mutableListOf<BaseItem>()
    private val backdrops = mutableListOf<UUID>()

    /** How often each page was asked for, by its first position */
    private val requests = mutableMapOf<Int, Int>()

    /** The pages after the first arrive once this completes */
    private val laterPages = CompletableDeferred<Unit>()
    private lateinit var activity: PageTestActivity
    private lateinit var page: CollectionDetailsFragment

    @Before
    fun setUp() {
        WholphinDispatchers.configure(dispatcher)
        activity = PageTestActivity.open()
        mockkObject(ContextMenuDialog)
        every { ContextMenuDialog.show(any(), any(), any(), any(), any(), any(), any()) } answers {
            menus += secondArg<ContextMenu.ForBaseItem>().item
            mockk(relaxed = true)
        }
    }

    @After
    fun tearDown() {
        unmockkObject(ContextMenuDialog)
        activity.finish()
        PageTestActivity.reset()
        WholphinDispatchers.reset()
    }

    private fun movies(count: Int) = List(count) { movie(name = "Movie ${it + 1}") }

    private suspend fun TestScope.open(movies: List<BaseItemDto>): CardRowView {
        val api = mockk<ApiClient>()
        every { api.itemsApi } returns
            mockk {
                coEvery { getItems(any<GetItemsRequest>()) } coAnswers {
                    val request = firstArg<GetItemsRequest>()
                    val start = request.startIndex ?: 0
                    requests.merge(start, 1, Int::plus)
                    if (start > 0) laterPages.await()
                    successQueryResult(movies.drop(start).take(request.limit!!), movies.size)
                }
            }
        val pager = ApiRequestPager(api, GetItemsRequest(), GetItemsRequestHandler, CoroutineScope(dispatcher), pageSize = 48).init()
        val state =
            CollectionState(
                loadingState = LoadingState.Success,
                collection = collection,
                verified = true,
                viewOptions = CollectionViewOptions(separateTypes = true),
                separateItems = mapOf(BaseItemKind.MOVIE to HomeRowLoadingState.Success(StringStringProvider("Movies"), pager)),
            )
        val model = mockk<CollectionViewModel>(relaxed = true)
        every { model.state } returns MutableStateFlow(state)
        every { model.navigateTo(any()) } answers { opened += firstArg<Destination>() }
        every { model.updateBackdrop(any()) } answers { backdrops += firstArg<BaseItem>().id }
        page = CollectionDetailsFragment()
        activity.show(
            page,
            Destination.MediaItem(collection),
            mapOf(
                "viewModel\$delegate" to lazyOf(model),
                "errorViewModel\$delegate" to lazyOf<Any>(mockk(relaxed = true)),
                "playlistViewModel\$delegate" to lazyOf<Any>(mockk(relaxed = true)),
                "navigationManager" to mockk<NavigationManager>(relaxed = true),
            ),
        )
        settle()
        return (page.requireView() as ViewGroup).descendants.filterIsInstance<CardRowView>().first()
    }

    private fun TestScope.settle() {
        repeat(3) {
            advanceUntilIdle()
            activity.settle()
        }
    }

    /** Scrolls to and focuses the card at [index] */
    private fun TestScope.focus(
        row: CardRowView,
        index: Int,
    ): BannerCardView {
        row.strip.requestFocus()
        row.strip.selectedPosition = index
        settle()
        return card(row, index)
    }

    private fun card(
        row: CardRowView,
        index: Int,
    ) = requireNotNull(row.strip.findViewHolderForAdapterPosition(index)) { "Card $index is not shown" }.itemView as BannerCardView

    @Test
    fun `the 49th movie fills in when its page arrives and can be opened`() =
        runTest(dispatcher) {
            val movies = movies(49)
            val row = open(movies)
            focus(row, 48)
            laterPages.complete(Unit)
            settle()

            val last = card(row, 48)
            assertEquals("Movie 49", last.frame.contentDescription)
            assertTrue("Focus left the row", row.strip.hasFocus())
            assertEquals(48, row.selectedIndex)
            assertEquals(movies[48].id, backdrops.last())

            last.frame.performClick()
            assertEquals(movies[48].id, (opened.single() as Destination.MediaItem).itemId)
            last.frame.performLongClick()
            assertEquals(listOf(movies[48].id), menus.map { it.id })
        }

    @Test
    fun `focus stays on the card it is on when a later page arrives`() =
        runTest(dispatcher) {
            val movies = movies(60)
            val row = open(movies)
            focus(row, 46)
            assertEquals(movies[46].id, backdrops.last())
            laterPages.complete(Unit)
            settle()
            assertEquals(46, row.selectedIndex)
            assertTrue(row.strip.hasFocus())
            assertEquals(movies[46].id, backdrops.last())
            assertEquals("Movie 49", card(row, 48).frame.contentDescription)
        }

    @Test
    fun `a very long row settles instead of asking for its pages over and over`() =
        runTest(dispatcher) {
            laterPages.complete(Unit)
            val row = open(movies(600))
            focus(row, 599)
            assertEquals("Movie 600", card(row, 599).frame.contentDescription)
            val asked = requests.values.sum()
            settle()
            settle()
            assertEquals(asked, requests.values.sum())
            assertTrue("Asked $requests", requests.values.all { it <= 2 })
        }
}
