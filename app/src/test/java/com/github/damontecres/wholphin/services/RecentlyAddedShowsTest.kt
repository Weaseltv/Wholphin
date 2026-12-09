package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.HomeRowConfig
import com.github.damontecres.wholphin.ui.successQueryResult
import com.github.damontecres.wholphin.ui.util.StringStringProvider
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import com.github.damontecres.wholphin.util.WholphinDispatchers
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.operations.ItemsApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDateTime
import java.util.UUID

/**
 * Recently Added TV Shows (owner 2026-12-08): a card's latest batch is counted from its episodes, newest first, down to
 * the first one added more than 24 hours before the newest; the show's overview is fetched once per show.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RecentlyAddedShowsTest {
    private val user = UUID.randomUUID()
    private val itemsApi = mockk<ItemsApi>()
    private val api = mockk<ApiClient>(relaxed = true)

    /** Each card's episodes' DateCreated, newest first */
    private val episodes = HashMap<UUID, List<LocalDateTime>>()

    /** Each show's overview */
    private val overviews = HashMap<UUID, String>()

    private val requests = ArrayList<GetItemsRequest>()
    private var failing = false
    private lateinit var oldIO: CoroutineDispatcher

    @Before
    fun setUp() {
        oldIO = WholphinDispatchers.IO
        every { api.itemsApi } returns itemsApi
        coEvery { itemsApi.getItems(any<GetItemsRequest>()) } answers {
            val request = firstArg<GetItemsRequest>()
            requests += request
            if (failing) throw IllegalStateException("server down")
            val ids = request.ids
            if (ids != null) {
                successQueryResult(
                    ids.filter { it in overviews }.map { BaseItemDto(id = it, type = BaseItemKind.SERIES, overview = overviews[it]) },
                )
            } else {
                val all = episodes[request.parentId].orEmpty()
                val start = request.startIndex ?: 0
                val page = all.drop(start).take(request.limit ?: all.size)
                successQueryResult(page.map { BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.EPISODE, dateCreated = it) })
            }
        }
    }

    @After
    fun tearDown() {
        WholphinDispatchers.IO = oldIO
    }

    private fun at(
        day: Int,
        hour: Int = 12,
    ) = LocalDateTime.of(2026, 12, day, hour, 0)

    private fun batch(
        count: Int,
        time: LocalDateTime,
    ) = List(count) { time.minusMinutes(it.toLong()) }

    private fun TestScope.service() =
        RecentlyAddedShows(api).also {
            WholphinDispatchers.IO = StandardTestDispatcher(testScheduler)
        }

    private fun card(
        type: BaseItemKind,
        seriesId: UUID? = null,
        overview: String? = null,
        name: String = type.name,
    ) = BaseItem(BaseItemDto(id = UUID.randomUUID(), type = type, name = name, seriesId = seriesId, overview = overview, indexNumber = 4))

    private fun showsRow(vararg cards: BaseItem) =
        HomeRowLoadingState.Success(
            StringStringProvider("TV Shows"),
            cards.toList(),
            rowType = HomeRowConfig.RecentlyAddedCombined(listOf(UUID.randomUUID()), collectionType = CollectionType.TVSHOWS),
        )

    private fun countRequests() = requests.filter { it.ids == null }

    @Test
    fun blackGoldCountsOnlyItsLatestBatch() =
        runTest {
            // 11 episodes added 2026-12-05, 32 on 2026-12-08: 32 New, not 43
            val blackGold = UUID.randomUUID()
            episodes[blackGold] = batch(32, at(8, 11)) + batch(11, at(5))
            assertEquals(32, service().latestBatch(user, blackGold))
            assertEquals(1, requests.size)
            val request = requests.single()
            assertEquals(blackGold, request.parentId)
            assertEquals(true, request.recursive)
            assertEquals(listOf(BaseItemKind.EPISODE), request.includeItemTypes)
            assertEquals(RecentlyAddedShows.PAGE_SIZE, request.limit)
        }

    @Test
    fun aLongShowStopsAtTheFirstOlderEpisode() =
        runTest {
            // Pawn Stars: 629 episodes, 28 in the latest batch: one page, not seven
            val pawnStars = UUID.randomUUID()
            episodes[pawnStars] = batch(28, at(8, 11)) + batch(601, at(18).minusMonths(2))
            assertEquals(28, service().latestBatch(user, pawnStars))
            assertEquals(1, requests.size)
        }

    @Test
    fun aBatchLongerThanAPageIsPagedThrough() =
        runTest {
            val fresh = UUID.randomUUID()
            episodes[fresh] = batch(250, at(8, 20)) + batch(5, at(1))
            assertEquals(250, service().latestBatch(user, fresh))
            assertEquals(listOf(0, 100, 200), requests.map { it.startIndex })

            requests.clear()
            val exact = UUID.randomUUID()
            episodes[exact] = batch(200, at(8, 20))
            assertEquals(200, service().latestBatch(user, exact))
            assertEquals(listOf(0, 100, 200), requests.map { it.startIndex })
        }

    @Test
    fun theWindowIsTwentyFourHoursFromTheNewest() =
        runTest {
            val show = UUID.randomUUID()
            // Exactly 24 hours before the newest still counts; a minute more doesn't
            episodes[show] = listOf(at(8, 12), at(8, 1), at(7, 12), at(7, 11).plusMinutes(59))
            assertEquals(3, service().latestBatch(user, show))
            // None: nothing new, and not a failure to ask again
            assertEquals(0, service().latestBatch(user, UUID.randomUUID()))
        }

    @Test
    fun cardsGetTheirCountsAndShowOverviews() =
        runTest {
            val service = service()
            val miaShow = UUID.randomUUID()
            val season = card(BaseItemKind.SEASON, seriesId = miaShow, overview = "")
            val series = card(BaseItemKind.SERIES, overview = "Its own")
            val episode = card(BaseItemKind.EPISODE, seriesId = UUID.randomUUID(), overview = "Its own too")
            episodes[season.id] = batch(26, at(8))
            episodes[series.id] = batch(79, at(8)) + batch(15, at(6))
            overviews[miaShow] = "Mia travels to Centopia."
            val row = showsRow(season, series, episode)

            // Before anything loads: every card is marked, with nothing in it yet
            val before = service.withExtras(listOf(row), service.loaded.value).single() as HomeRowLoadingState.Success
            assertEquals(listOf("S4", null), before.items.take(2).map { it!!.ui.episodeUnplayedCornerText })

            service.request(this, user, listOf(row))
            advanceUntilIdle()
            val after = service.withExtras(listOf(row), service.loaded.value).single() as HomeRowLoadingState.Success
            assertEquals(listOf("S4 · 26 New", "79 New"), after.items.take(2).map { it!!.ui.episodeUnplayedCornerText })
            assertEquals("Mia travels to Centopia.", after.items[0]!!.recentlyAdded?.seriesOverview)
            // Only the season without an overview needed its show's, in one request
            assertEquals(listOf(listOf(miaShow)), requests.mapNotNull { it.ids })
            assertEquals(2, countRequests().size)

            // Asked again (Home updated or came back): nothing is fetched twice
            service.request(this, user, listOf(row))
            advanceUntilIdle()
            assertEquals(3, requests.size)
        }

    @Test
    fun aCardIsNotAskedForTwiceWhileInFlight() =
        runTest {
            val service = service()
            val season = card(BaseItemKind.SEASON, overview = "x")
            episodes[season.id] = batch(3, at(8))
            service.request(this, user, listOf(showsRow(season)))
            service.request(this, user, listOf(showsRow(season)))
            advanceUntilIdle()
            assertEquals(1, countRequests().size)
            assertEquals(3, service.loaded.value.counts[season.id])
        }

    @Test
    fun aFailedCountShowsNoNumberAndIsRetriedLater() =
        runTest {
            val service = service()
            var now = 0L
            service.clock = { now }
            val series = card(BaseItemKind.SERIES, overview = "x")
            episodes[series.id] = batch(13, at(8))
            failing = true
            service.request(this, user, listOf(showsRow(series)))
            advanceUntilIdle()
            val row = service.withExtras(listOf(showsRow(series)), service.loaded.value).single() as HomeRowLoadingState.Success
            assertNull(
                row.items
                    .single()!!
                    .ui.episodeUnplayedCornerText,
            )

            failing = false
            service.request(this, user, listOf(showsRow(series)))
            advanceUntilIdle()
            assertEquals(1, requests.size)

            now += RecentlyAddedShows.RETRY_AFTER.inWholeMilliseconds
            service.request(this, user, listOf(showsRow(series)))
            advanceUntilIdle()
            assertEquals(13, service.loaded.value.counts[series.id])
        }

    @Test
    fun aCountIsTakenAgainOnceItsOldTheOldOneShownMeanwhile() =
        runTest {
            val service = service()
            var now = 0L
            service.clock = { now }
            val season = card(BaseItemKind.SEASON, overview = "x")
            episodes[season.id] = batch(3, at(8))
            service.request(this, user, listOf(showsRow(season)))
            advanceUntilIdle()

            // Two more episodes of the same season, under the same card
            episodes[season.id] = batch(5, at(9))
            now += RecentlyAddedShows.COUNT_FRESH_FOR.inWholeMilliseconds - 1
            service.request(this, user, listOf(showsRow(season)))
            advanceUntilIdle()
            assertEquals(1, countRequests().size)
            assertEquals(3, service.loaded.value.counts[season.id])

            now += 1
            service.request(this, user, listOf(showsRow(season)))
            assertEquals(3, service.loaded.value.counts[season.id])
            advanceUntilIdle()
            assertEquals(2, countRequests().size)
            assertEquals(5, service.loaded.value.counts[season.id])
        }

    @Test
    fun anotherProfileStartsOver() =
        runTest {
            val service = service()
            val season = card(BaseItemKind.SEASON, overview = "x")
            episodes[season.id] = batch(3, at(8))
            service.request(this, user, listOf(showsRow(season)))
            advanceUntilIdle()
            assertEquals(3, service.loaded.value.counts[season.id])

            service.request(this, UUID.randomUUID(), listOf(showsRow(season)))
            assertTrue(
                service.loaded.value.counts
                    .isEmpty(),
            )
            advanceUntilIdle()
            assertEquals(2, countRequests().size)
        }

    @Test
    fun otherRowsAreLeftAlone() =
        runTest {
            val service = service()
            val movies =
                HomeRowLoadingState.Success(
                    StringStringProvider("Movies"),
                    listOf(card(BaseItemKind.MOVIE)),
                    rowType = HomeRowConfig.RecentlyAddedCombined(listOf(UUID.randomUUID()), collectionType = CollectionType.MOVIES),
                )
            val streaming = HomeRowLoadingState.Success(StringStringProvider("Streaming"), listOf(card(BaseItemKind.SERIES)))
            val rows = listOf(movies, streaming)
            service.request(this, user, rows)
            advanceUntilIdle()
            assertTrue(requests.isEmpty())
            val shown = service.withExtras(rows, service.loaded.value)
            assertSame(movies, shown[0])
            assertSame(streaming, shown[1])
        }

    @Test
    fun theViewMorePageCountsOnlyTheCardsItShowsWithoutOverviews() =
        runTest {
            val service = service()
            val shown = card(BaseItemKind.SEASON, seriesId = UUID.randomUUID(), overview = "")
            val offScreen = card(BaseItemKind.SERIES)
            episodes[shown.id] = batch(26, at(8))
            episodes[offScreen.id] = batch(79, at(8))
            service.requestCards(this, user, listOf(shown), withOverviews = false)
            // An episode has no count to take
            service.requestCards(this, user, listOf(card(BaseItemKind.EPISODE, seriesId = UUID.randomUUID())), withOverviews = false)
            advanceUntilIdle()
            assertEquals(listOf(shown.id), requests.map { it.parentId })
            val page = service.withExtras(listOf(showsRow(shown, offScreen)), service.loaded.value).single() as HomeRowLoadingState.Success
            assertEquals(listOf("S4 · 26 New", null), page.items.map { it!!.ui.episodeUnplayedCornerText })
        }

    @Test
    fun onlyTheCardsWhoseExtrasChangedAreNew() =
        runTest {
            val service = service()
            val counted = card(BaseItemKind.SEASON, overview = "x")
            val waiting = card(BaseItemKind.SERIES, overview = "x")
            val movie = card(BaseItemKind.MOVIE)
            episodes[counted.id] = batch(3, at(8))
            val row = showsRow(counted, waiting, movie)
            val before = (service.withExtras(listOf(row), service.loaded.value).single() as HomeRowLoadingState.Success).items
            service.requestCards(this, user, listOf(counted))
            advanceUntilIdle()
            val after = (service.withExtras(listOf(row), service.loaded.value).single() as HomeRowLoadingState.Success).items
            assertEquals("S4 · 3 New", after[0]!!.ui.episodeUnplayedCornerText)
            assertTrue(before[0] !== after[0])
            assertSame(before[1], after[1])
            assertSame(movie, after[2])
        }

    @Test
    fun theSameRowAndExtrasGiveTheSameCards() =
        runTest {
            val service = service()
            val row = showsRow(card(BaseItemKind.SEASON, overview = "x"))
            val loaded = service.loaded.value
            assertSame(service.withExtras(listOf(row), loaded)[0], service.withExtras(listOf(row), loaded)[0])
        }
}
