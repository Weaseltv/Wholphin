package com.github.damontecres.wholphin.services

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.github.damontecres.wholphin.api.seerr.RequestApi
import com.github.damontecres.wholphin.api.seerr.SeerrApiClient
import com.github.damontecres.wholphin.api.seerr.model.MediaInfo
import com.github.damontecres.wholphin.api.seerr.model.MediaRequest
import com.github.damontecres.wholphin.api.seerr.model.PageInfo
import com.github.damontecres.wholphin.api.seerr.model.Season
import com.github.damontecres.wholphin.api.seerr.model.SeasonRequest
import com.github.damontecres.wholphin.api.seerr.model.User
import com.github.damontecres.wholphin.api.seerr.model.UserUserIdRequestsGet200Response
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RequestsForegroundTest {
    @Test
    fun previousSignalsUseTheInitialReadAndSignalsDuringItStillRefresh() =
        runTest {
            WholphinDispatchers.configure(StandardTestDispatcher(testScheduler))
            try {
                val current = mockk<CurrentSeerr>()
                every { current.user.jellyfinUserRowId } returns 4
                every { current.server.url } returns "https://fixture.invalid"
                every { current.config.id } returns 6
                val connections = mockk<SeerrServerRepository>()
                every { connections.connection } returns MutableStateFlow(SeerrConnectionStatus.Success(current))
                val servers = mockk<ServerRepository>()
                every { servers.currentUser!!.rowId } returns 4
                val client = mockk<SeerrApiClient>()
                val requests = mockk<RequestApi>()
                every { client.requestApi } returns requests
                val service = mockk<SeerrService>()
                every { service.api } returns client
                val progress = mockk<RequestProgressRepository>()
                every { progress.setHasInProgressRequests(any()) } just runs
                coEvery { progress.runForeground(any(), any(), any()) } coAnswers { awaitCancellation() }
                val store = mockk<DataStore<Preferences>>()
                every { store.data } returns flowOf(emptyPreferences())
                coEvery { store.updateData(any()) } returns emptyPreferences()

                val hold = CompletableDeferred<Unit>()
                var reads = 0
                coEvery {
                    requests.requestGet(
                        take = 50,
                        skip = 0,
                        filter = RequestApi.FilterRequestGet.ALL,
                        sort = RequestApi.SortRequestGet.ADDED,
                        requestedBy = 6,
                    )
                } coAnswers {
                    if (++reads == 2) hold.await()
                    UserUserIdRequestsGet200Response(results = emptyList())
                }
                val repository =
                    RequestStatusRepository(
                        mockk(relaxed = true),
                        progress,
                        service,
                        connections,
                        servers,
                        KeyValueService(store),
                        backgroundScope,
                    )
                runCurrent()
                repository.refresh()
                val first = backgroundScope.launch { repository.runForeground() }
                runCurrent()
                assertTrue(repository.state.value.syncComplete)
                assertEquals(1, reads)
                first.cancelAndJoin()

                // Opening Requests while returning to the foreground still needs just one initial read.
                repository.refresh()
                val second = backgroundScope.launch { repository.runForeground() }
                runCurrent()
                assertEquals(2, reads)
                repository.refresh()
                repository.refresh()
                hold.complete(Unit)
                runCurrent()
                assertEquals(3, reads)
                advanceTimeBy(59_999)
                runCurrent()
                assertEquals(3, reads)
                advanceTimeBy(1)
                runCurrent()
                assertEquals(4, reads)
                second.cancelAndJoin()
            } finally {
                WholphinDispatchers.reset()
            }
        }

    @Test
    fun warmSyncUsesDeltaSortModifiedAndFallsBackWhenTotalCountChanges() =
        runTest {
            WholphinDispatchers.configure(StandardTestDispatcher(testScheduler))
            try {
                val current = mockk<CurrentSeerr>()
                every { current.user.jellyfinUserRowId } returns 4
                every { current.server.url } returns "https://fixture.invalid"
                every { current.config.id } returns 6
                val connections = mockk<SeerrServerRepository>()
                every { connections.connection } returns MutableStateFlow(SeerrConnectionStatus.Success(current))
                val servers = mockk<ServerRepository>()
                every { servers.currentUser!!.rowId } returns 4
                val client = mockk<SeerrApiClient>()
                val requests = mockk<RequestApi>()
                every { client.requestApi } returns requests
                val service = mockk<SeerrService>()
                every { service.api } returns client
                val progress = mockk<RequestProgressRepository>()
                every { progress.setHasInProgressRequests(any()) } just runs
                coEvery { progress.runForeground(any(), any(), any()) } coAnswers { awaitCancellation() }
                val store = mockk<DataStore<Preferences>>()
                every { store.data } returns flowOf(emptyPreferences())
                coEvery { store.updateData(any()) } returns emptyPreferences()

                val readyMovie =
                    MediaRequest(
                        id = 10,
                        status = 2,
                        type = "movie",
                        createdAt = "2026-12-10T10:00:00Z",
                        updatedAt = "2026-12-10T10:05:00Z",
                        requestedBy = User(id = 6),
                        media = MediaInfo(tmdbId = 100, status = 5, updatedAt = "2026-12-10T10:05:00Z"),
                    )
                val secondMovie =
                    readyMovie.copy(
                        id = 11,
                        media = MediaInfo(tmdbId = 101, status = 5, updatedAt = "2026-12-11T10:05:00Z"),
                    )
                var deltaTotal = 1
                coEvery {
                    requests.requestGet(
                        take = 50,
                        skip = 0,
                        filter = RequestApi.FilterRequestGet.ALL,
                        sort = RequestApi.SortRequestGet.ADDED,
                        requestedBy = 6,
                    )
                } answers {
                    val list = if (deltaTotal == 1) listOf(readyMovie) else listOf(readyMovie, secondMovie)
                    UserUserIdRequestsGet200Response(pageInfo = PageInfo(page = 1, pages = 1, results = list.size), results = list)
                }
                coEvery {
                    requests.requestGet(
                        take = 10,
                        skip = 0,
                        filter = RequestApi.FilterRequestGet.ALL,
                        sort = RequestApi.SortRequestGet.MODIFIED,
                        requestedBy = 6,
                    )
                } answers {
                    val list = if (deltaTotal == 1) listOf(readyMovie) else listOf(secondMovie, readyMovie)
                    UserUserIdRequestsGet200Response(pageInfo = PageInfo(page = 1, pages = 1, results = deltaTotal), results = list)
                }

                val repository =
                    RequestStatusRepository(
                        mockk(relaxed = true),
                        progress,
                        service,
                        connections,
                        servers,
                        KeyValueService(store),
                        backgroundScope,
                    )
                repository.nowMillis = { testScheduler.currentTime + 1_000L }
                val job = backgroundScope.launch { repository.runForeground() }
                runCurrent()
                assertEquals(1, repository.state.value.items.size)
                coVerify(exactly = 1) {
                    requests.requestGet(
                        take = 50,
                        skip = 0,
                        filter = RequestApi.FilterRequestGet.ALL,
                        sort = RequestApi.SortRequestGet.ADDED,
                        requestedBy = 6,
                    )
                }

                // Warm refresh within 5 minutes uses delta (take=10, sort=MODIFIED) with zero full take=50 calls.
                repository.refresh()
                runCurrent()
                coVerify(exactly = 1) {
                    requests.requestGet(
                        take = 10,
                        skip = 0,
                        filter = RequestApi.FilterRequestGet.ALL,
                        sort = RequestApi.SortRequestGet.MODIFIED,
                        requestedBy = 6,
                    )
                }
                coVerify(exactly = 1) {
                    requests.requestGet(
                        take = 50,
                        skip = 0,
                        filter = RequestApi.FilterRequestGet.ALL,
                        sort = RequestApi.SortRequestGet.ADDED,
                        requestedBy = 6,
                    )
                }

                // When a new request appears (pageInfo.results changes 1 -> 2), delta seamlessly falls back to full sync.
                deltaTotal = 2
                repository.refresh()
                runCurrent()
                assertEquals(2, repository.state.value.items.size)
                coVerify(exactly = 2) {
                    requests.requestGet(
                        take = 50,
                        skip = 0,
                        filter = RequestApi.FilterRequestGet.ALL,
                        sort = RequestApi.SortRequestGet.ADDED,
                        requestedBy = 6,
                    )
                }
                job.cancelAndJoin()
            } finally {
                WholphinDispatchers.reset()
            }
        }

    @Test
    fun warmDeltaSyncSkipsRedundantDetailFetchesForTopNonTerminalMovieAndUnpromotedTv() =
        runTest {
            WholphinDispatchers.configure(StandardTestDispatcher(testScheduler))
            try {
                val current = mockk<CurrentSeerr>()
                every { current.user.jellyfinUserRowId } returns 4
                every { current.server.url } returns "https://fixture.invalid"
                every { current.config.id } returns 6
                val connections = mockk<SeerrServerRepository>()
                every { connections.connection } returns MutableStateFlow(SeerrConnectionStatus.Success(current))
                val servers = mockk<ServerRepository>()
                every { servers.currentUser!!.rowId } returns 4
                val client = mockk<SeerrApiClient>()
                val requests = mockk<RequestApi>()
                every { client.requestApi } returns requests
                val service = mockk<SeerrService>()
                every { service.api } returns client
                val progress = mockk<RequestProgressRepository>()
                every { progress.setHasInProgressRequests(any()) } just runs
                coEvery { progress.runForeground(any(), any(), any()) } coAnswers { awaitCancellation() }
                val store = mockk<DataStore<Preferences>>()
                every { store.data } returns flowOf(emptyPreferences())
                coEvery { store.updateData(any()) } returns emptyPreferences()

                val waitingMovie =
                    MediaRequest(
                        id = 20,
                        status = 2,
                        type = "movie",
                        createdAt = "2026-12-12T09:00:00Z",
                        updatedAt = "2026-12-12T10:00:00Z",
                        requestedBy = User(id = 6),
                        media = MediaInfo(tmdbId = 200, status = 3, updatedAt = "2026-12-12T10:00:00Z"),
                    )
                val waitingTv =
                    MediaRequest(
                        id = 21,
                        status = 2,
                        type = "tv",
                        createdAt = "2026-12-12T08:00:00Z",
                        updatedAt = "2026-12-12T09:00:00Z",
                        requestedBy = User(id = 6),
                        seasons = listOf(SeasonRequest(seasonNumber = 1)),
                        media = MediaInfo(tmdbId = 201, status = 3, updatedAt = "2026-12-12T09:00:00Z"),
                    )
                var tvReady = false
                coEvery {
                    requests.requestGet(
                        take = 50,
                        skip = 0,
                        filter = RequestApi.FilterRequestGet.ALL,
                        sort = RequestApi.SortRequestGet.ADDED,
                        requestedBy = 6,
                    )
                } answers {
                    UserUserIdRequestsGet200Response(
                        pageInfo = PageInfo(page = 1, pages = 1, results = 2),
                        results = listOf(waitingMovie, waitingTv),
                    )
                }
                coEvery {
                    requests.requestGet(
                        take = 10,
                        skip = 0,
                        filter = RequestApi.FilterRequestGet.ALL,
                        sort = RequestApi.SortRequestGet.MODIFIED,
                        requestedBy = 6,
                    )
                } answers {
                    val tvRow =
                        if (tvReady) {
                            waitingTv.copy(
                                updatedAt = "2026-12-12T10:30:00Z",
                                media = MediaInfo(tmdbId = 201, status = 5, updatedAt = "2026-12-12T10:30:00Z"),
                            )
                        } else {
                            waitingTv
                        }
                    UserUserIdRequestsGet200Response(
                        pageInfo = PageInfo(page = 1, pages = 1, results = 2),
                        results = listOf(waitingMovie, tvRow),
                    )
                }
                coEvery { requests.requestRequestIdGet("21") } answers {
                    val seasonStatus = if (tvReady) 5 else 3
                    waitingTv.copy(
                        updatedAt = if (tvReady) "2026-12-12T10:30:00Z" else waitingTv.updatedAt,
                        media =
                            MediaInfo(
                                tmdbId = 201,
                                status = seasonStatus,
                                updatedAt = if (tvReady) "2026-12-12T10:30:00Z" else waitingTv.media?.updatedAt,
                                seasons = listOf(Season(seasonNumber = 1, status = seasonStatus)),
                            ),
                    )
                }

                val repository =
                    RequestStatusRepository(
                        mockk(relaxed = true),
                        progress,
                        service,
                        connections,
                        servers,
                        KeyValueService(store),
                        backgroundScope,
                    )
                repository.nowMillis = { testScheduler.currentTime + 1_000L }
                val job = backgroundScope.launch { repository.runForeground() }
                runCurrent()
                coVerify(exactly = 1) { requests.requestRequestIdGet("21") }
                coVerify(exactly = 0) { requests.requestRequestIdGet("20") }

                // Unchanged warm delta skips redundant request/{id} for both the top-10 movie and unpromoted TV show.
                repository.refresh()
                runCurrent()
                coVerify(exactly = 1) { requests.requestRequestIdGet("21") }
                coVerify(exactly = 0) { requests.requestRequestIdGet("20") }

                // When Seerr promotes media.status to 5, warm delta fetches season details and marks the show READY.
                tvReady = true
                repository.refresh()
                runCurrent()
                coVerify(exactly = 2) { requests.requestRequestIdGet("21") }
                assertEquals(
                    RequestStageKind.READY,
                    repository.state.value.items
                        .first { it.request.id == 21 }
                        .stage.kind,
                )
                job.cancelAndJoin()
            } finally {
                WholphinDispatchers.reset()
            }
        }

    @Test
    fun fullSyncFetchesMultiPageHistoryInParallelAfterFirstPage() =
        runTest {
            WholphinDispatchers.configure(StandardTestDispatcher(testScheduler))
            try {
                val current = mockk<CurrentSeerr>()
                every { current.user.jellyfinUserRowId } returns 4
                every { current.server.url } returns "https://fixture.invalid"
                every { current.config.id } returns 6
                val connections = mockk<SeerrServerRepository>()
                every { connections.connection } returns MutableStateFlow(SeerrConnectionStatus.Success(current))
                val servers = mockk<ServerRepository>()
                every { servers.currentUser!!.rowId } returns 4
                val client = mockk<SeerrApiClient>()
                val requests = mockk<RequestApi>()
                every { client.requestApi } returns requests
                val service = mockk<SeerrService>()
                every { service.api } returns client
                val progress = mockk<RequestProgressRepository>()
                every { progress.setHasInProgressRequests(any()) } just runs
                coEvery { progress.runForeground(any(), any(), any()) } coAnswers { awaitCancellation() }
                val store = mockk<DataStore<Preferences>>()
                every { store.data } returns flowOf(emptyPreferences())
                coEvery { store.updateData(any()) } returns emptyPreferences()

                fun movieRow(id: Int) =
                    MediaRequest(
                        id = id,
                        status = 2,
                        type = "movie",
                        createdAt = "2026-12-10T10:00:00Z",
                        updatedAt = "2026-12-10T10:05:00Z",
                        requestedBy = User(id = 6),
                        media = MediaInfo(tmdbId = 1000 + id, status = 5, updatedAt = "2026-12-10T10:05:00Z"),
                    )

                val page2Gate = CompletableDeferred<Unit>()
                val page3Gate = CompletableDeferred<Unit>()
                var page2Started = false
                var page3Started = false

                coEvery {
                    requests.requestGet(
                        take = 50,
                        skip = 0,
                        filter = RequestApi.FilterRequestGet.ALL,
                        sort = RequestApi.SortRequestGet.ADDED,
                        requestedBy = 6,
                    )
                } returns
                    UserUserIdRequestsGet200Response(
                        pageInfo = PageInfo(page = 1, pages = 3, results = 105),
                        results = (1..50).map(::movieRow),
                    )
                coEvery {
                    requests.requestGet(
                        take = 50,
                        skip = 50,
                        filter = RequestApi.FilterRequestGet.ALL,
                        sort = RequestApi.SortRequestGet.ADDED,
                        requestedBy = 6,
                    )
                } coAnswers {
                    page2Started = true
                    page2Gate.await()
                    UserUserIdRequestsGet200Response(
                        pageInfo = PageInfo(page = 2, pages = 3, results = 105),
                        results = (51..100).map(::movieRow),
                    )
                }
                coEvery {
                    requests.requestGet(
                        take = 50,
                        skip = 100,
                        filter = RequestApi.FilterRequestGet.ALL,
                        sort = RequestApi.SortRequestGet.ADDED,
                        requestedBy = 6,
                    )
                } coAnswers {
                    page3Started = true
                    page3Gate.await()
                    UserUserIdRequestsGet200Response(
                        pageInfo = PageInfo(page = 3, pages = 3, results = 105),
                        results = (101..105).map(::movieRow),
                    )
                }

                val repository =
                    RequestStatusRepository(
                        mockk(relaxed = true),
                        progress,
                        service,
                        connections,
                        servers,
                        KeyValueService(store),
                        backgroundScope,
                    )
                val job = backgroundScope.launch { repository.runForeground() }
                runCurrent()
                assertTrue("page 2 should start immediately after page 1", page2Started)
                assertTrue("page 3 should start in parallel with page 2", page3Started)

                page2Gate.complete(Unit)
                page3Gate.complete(Unit)
                runCurrent()
                assertEquals(105, repository.state.value.items.size)
                assertTrue(repository.state.value.syncComplete)
                job.cancelAndJoin()
            } finally {
                WholphinDispatchers.reset()
            }
        }
}
