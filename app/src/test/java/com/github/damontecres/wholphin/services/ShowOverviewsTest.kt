package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.RecentlyAddedExtras
import com.github.damontecres.wholphin.util.WholphinDispatchers
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.Response
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.api.operations.UserLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

/** A season's banner or details header shows its own overview, else its show's (owner 2026-12-09) */
@OptIn(ExperimentalCoroutinesApi::class)
class ShowOverviewsTest {
    private val userLibraryApi = mockk<UserLibraryApi>()
    private val api = mockk<ApiClient>(relaxed = true)

    /** The shows on the server and their overviews */
    private val shows = HashMap<UUID, String?>()
    private val asked = ArrayList<UUID>()
    private var failing = false
    private lateinit var oldIO: CoroutineDispatcher

    private var profile: UUID? = UUID.randomUUID()
    private val mia = UUID.randomUUID()
    private val miaOverview = "Mia travels to Centopia."

    @Before
    fun setUp() {
        oldIO = WholphinDispatchers.IO
        shows[mia] = miaOverview
        every { api.userLibraryApi } returns userLibraryApi
        coEvery { userLibraryApi.getItem(any(), any()) } answers {
            val id = firstArg<UUID>()
            asked += id
            if (failing) throw IllegalStateException("server down")
            if (id !in shows) throw InvalidStatusException(404, null)
            Response(BaseItemDto(id = id, type = BaseItemKind.SERIES, overview = shows[id]), 200, emptyMap())
        }
    }

    @After
    fun tearDown() {
        WholphinDispatchers.IO = oldIO
        Dispatchers.resetMain()
    }

    private fun TestScope.service() =
        ShowOverviews(api, mockk(relaxed = true)).also {
            it.currentUser = { profile }
            val dispatcher = StandardTestDispatcher(testScheduler)
            WholphinDispatchers.IO = dispatcher
            Dispatchers.setMain(dispatcher)
            it.scope = this
        }

    private fun season(
        seriesId: UUID? = mia,
        overview: String? = "",
        recentlyAdded: RecentlyAddedExtras? = null,
    ) = BaseItem(
        BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.SEASON, name = "Season 4", seriesId = seriesId, overview = overview),
        recentlyAdded = recentlyAdded,
    )

    @Test
    fun aSeasonWithoutAnOverviewShowsItsShows() =
        runTest {
            val service = service()
            val item = season()
            var told = 0
            assertNull(service.headerOverview(item) { told++ })
            advanceUntilIdle()
            assertEquals(1, told)
            assertEquals(miaOverview, service.headerOverview(item) { told++ })
            // Kept: another season of the show doesn't ask again
            assertEquals(miaOverview, service.headerOverview(season()) { told++ })
            assertEquals(listOf(mia), asked)
            assertEquals(1, told)
        }

    @Test
    fun itsOwnOverviewComesFirst() =
        runTest {
            val service = service()
            assertEquals("Mia returns.", service.headerOverview(season(overview = "Mia returns.")) {})
            advanceUntilIdle()
            assertTrue(asked.isEmpty())
        }

    @Test
    fun recentlyAddedCardsBringTheirShowsWithTheRow() =
        runTest {
            val service = service()
            assertEquals(miaOverview, service.headerOverview(season(recentlyAdded = RecentlyAddedExtras(seriesOverview = miaOverview))) {})
            // Still loading with the row: not asked for here
            assertNull(service.headerOverview(season(recentlyAdded = RecentlyAddedExtras())) {})
            val episode =
                BaseItem(
                    BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.EPISODE, seriesId = mia, overview = ""),
                    recentlyAdded = RecentlyAddedExtras(seriesOverview = miaOverview),
                )
            assertEquals(miaOverview, service.headerOverview(episode) {})
            advanceUntilIdle()
            assertTrue(asked.isEmpty())
        }

    @Test
    fun onlySeasonsTakeTheirShows() =
        runTest {
            val service = service()
            val episode = BaseItem(BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.EPISODE, seriesId = mia, overview = ""))
            assertNull(service.headerOverview(episode) {})
            val series = BaseItem(BaseItemDto(id = mia, type = BaseItemKind.SERIES, overview = miaOverview))
            assertEquals(miaOverview, service.headerOverview(series) {})
            assertNull(service.headerOverview(null) {})
            assertNull(service.headerOverview(season(seriesId = null)) {})
            advanceUntilIdle()
            assertTrue(asked.isEmpty())
        }

    @Test
    fun aShowIsAskedForOnceAndEveryHeaderWaitingIsTold() =
        runTest {
            val service = service()
            var told = 0
            service.headerOverview(season()) { told++ }
            service.headerOverview(season()) { told++ }
            advanceUntilIdle()
            assertEquals(listOf(mia), asked)
            assertEquals(2, told)
        }

    @Test
    fun aShowWithoutOneIsNotAskedForAgain() =
        runTest {
            val service = service()
            val quiet = UUID.randomUUID()
            shows[quiet] = null
            val gone = UUID.randomUUID()
            var told = 0
            service.headerOverview(season(seriesId = quiet)) { told++ }
            service.headerOverview(season(seriesId = gone)) { told++ }
            advanceUntilIdle()
            assertEquals(0, told)
            assertEquals("", service.cached(quiet))
            assertEquals("", service.cached(gone))
            assertNull(service.headerOverview(season(seriesId = quiet)) { told++ })
            advanceUntilIdle()
            assertEquals(2, asked.size)
        }

    @Test
    fun anotherProfileStartsOver() =
        runTest {
            val service = service()
            val hidden = UUID.randomUUID()
            // Hidden from this profile (a kid's): none to give
            service.headerOverview(season(seriesId = hidden)) {}
            advanceUntilIdle()
            assertEquals("", service.cached(hidden))

            profile = UUID.randomUUID()
            shows[hidden] = "Seen by grown-ups."
            var told = 0
            assertNull(service.headerOverview(season(seriesId = hidden)) { told++ })
            advanceUntilIdle()
            assertEquals(1, told)
            assertEquals("Seen by grown-ups.", service.cached(hidden))
        }

    @Test
    fun anAnswerForTheLastProfileIsNotKept() =
        runTest {
            val service = service()
            service.headerOverview(season()) {}
            profile = UUID.randomUUID()
            advanceUntilIdle()
            assertNull(service.cached(mia))
        }

    @Test
    fun aFailureIsTriedAgainLater() =
        runTest {
            val service = service()
            var now = 0L
            service.clock = { now }
            failing = true
            var told = 0
            assertNull(service.headerOverview(season()) { told++ })
            advanceUntilIdle()
            assertNull(service.cached(mia))

            failing = false
            assertNull(service.headerOverview(season()) { told++ })
            advanceUntilIdle()
            assertEquals(1, asked.size)

            now += ShowOverviews.RETRY_AFTER.inWholeMilliseconds
            service.headerOverview(season()) { told++ }
            advanceUntilIdle()
            assertEquals(2, asked.size)
            assertEquals(1, told)
            assertEquals(miaOverview, service.headerOverview(season()) { told++ })
        }
}
