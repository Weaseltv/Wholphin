package com.github.damontecres.wholphin.ui.discover

import androidx.lifecycle.ViewModelStore
import com.github.damontecres.wholphin.api.seerr.SeerrApiClient
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.DiscoverItem
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.services.SeerrSearchResult
import com.github.damontecres.wholphin.services.SeerrService
import com.github.damontecres.wholphin.ui.search.SearchResult
import com.github.damontecres.wholphin.util.WholphinDispatchers
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class DiscoverSearchViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val originalIO = WholphinDispatchers.IO
    private val store = ViewModelStore()
    private val service = mockk<SeerrService>()
    private val servers = mockk<ServerRepository>()
    private var member =
        JellyfinUser(rowId = 1, id = UUID.randomUUID(), name = "adult", serverId = UUID.randomUUID(), accessToken = "a")
    private lateinit var model: DiscoverSearchViewModel

    @Before
    fun setup() {
        Dispatchers.setMain(dispatcher)
        WholphinDispatchers.IO = dispatcher
        every { service.api } returns mockk()
        coEvery { service.search(any(), any(), any()) } returns emptyList()
        every { servers.currentUser } answers { member }
        coEvery { service.awaitClient(any()) } coAnswers { service.api }
        model = DiscoverSearchViewModel(mockk(), service, mockk(), mockk(), servers)
        store.put("search", model)
    }

    @After
    fun cleanup() {
        store.clear()
        Dispatchers.resetMain()
        WholphinDispatchers.IO = originalIO
    }

    @Test
    fun `typing sends only the final trimmed title after 200ms for 3+ chars, 300ms for 2 chars, and 16ms for whole edit`() =
        runTest(dispatcher) {
            model.search("d")
            advanceUntilIdle()
            coVerify(exactly = 0) { service.search(any(), any(), any()) }
            model.search("dr")
            advanceTimeBy(299)
            runCurrent()
            coVerify(exactly = 0) { service.search(any(), any(), any()) }
            advanceTimeBy(1)
            runCurrent()
            coVerify(exactly = 1) { service.search(any(), "dr", 1) }

            model.search("dra")
            advanceTimeBy(199)
            model.search("  dragon  ")
            advanceTimeBy(199)
            runCurrent()
            coVerify(exactly = 0) { service.search(any(), "dragon", 1) }
            advanceTimeBy(1)
            runCurrent()
            coVerify(exactly = 1) { service.search(any(), "dragon", 1) }
            assertTrue(model.seerrResults.value is SearchResult.SuccessSeerr)

            model.search("shrek", whole = true)
            advanceTimeBy(15)
            runCurrent()
            coVerify(exactly = 0) { service.search(any(), "shrek", 1) }
            advanceTimeBy(1)
            runCurrent()
            coVerify(exactly = 1) { service.search(any(), "shrek", 1) }
        }

    @Test
    fun `keyboard or voice submission bypasses debounce without a duplicate request`() =
        runTest(dispatcher) {
            model.search("dragon")
            advanceTimeBy(100)
            model.search("dragon", immediate = true)
            runCurrent()
            coVerify(exactly = 1) { service.search(any(), "dragon", 1) }
            // Compose observes the same query after voice input or keyboard submission.
            model.search("dragon")
            advanceUntilIdle()
            coVerify(exactly = 1) { service.search(any(), any(), any()) }
        }

    @Test
    fun `submitting a displayed typed result keeps the same cards without another search`() =
        runTest(dispatcher) {
            val movie = SeerrSearchResult(id = 1, mediaType = "movie", title = "Dragon")
            coEvery { service.search(any(), "dragon", 1) } returns listOf(movie)
            coEvery { service.createDiscoverItem(movie) } returns mockk()
            model.search("dragon")
            advanceUntilIdle()
            val displayed = model.seerrResults.value as SearchResult.SuccessSeerr
            assertEquals(1, displayed.items.size)
            model.search("  dragon ", immediate = true)
            assertSame(displayed, model.seerrResults.value)
            advanceUntilIdle()
            coVerify(exactly = 1) { service.search(any(), any(), any()) }
        }

    @Test
    fun `submit joins an active search and reuses its empty result only until cleared`() =
        runTest(dispatcher) {
            coEvery { service.search(any(), "dragon", 1) } coAnswers {
                delay(500)
                emptyList()
            }
            model.search("dragon")
            advanceTimeBy(301)
            model.search("dragon", immediate = true)
            advanceUntilIdle()
            val empty = SearchResult.SuccessSeerr(emptyList())
            assertEquals(empty, model.seerrResults.value)
            model.search("dragon", immediate = true)
            assertEquals(empty, model.seerrResults.value)
            advanceUntilIdle()
            coVerify(exactly = 1) { service.search(any(), "dragon", 1) }
            model.search("")
            assertEquals(SearchResult.NoQuery, model.seerrResults.value)
            model.search("dragon", immediate = true)
            advanceUntilIdle()
            coVerify(exactly = 2) { service.search(any(), "dragon", 1) }
        }

    @Test
    fun `a new Seerr client does not reuse the previous session's result`() =
        runTest(dispatcher) {
            model.search("dragon", immediate = true)
            advanceUntilIdle()
            every { service.api } returns mockk()
            model.search("dragon", immediate = true)
            advanceUntilIdle()
            coVerify(exactly = 2) { service.search(any(), "dragon", 1) }
        }

    @Test
    fun `badges can refresh after returning from details or 30 seconds on the same page`() =
        runTest(dispatcher) {
            model.nowMillis = { testScheduler.currentTime }
            val client = service.api
            model.search("dragon", immediate = true)
            advanceUntilIdle()
            advanceTimeBy(29_999)
            model.search("dragon", immediate = true)
            runCurrent()
            coVerify(exactly = 1) { service.search(client, "dragon", 1) }
            advanceTimeBy(1)
            model.search("dragon", immediate = true)
            advanceUntilIdle()
            coVerify(exactly = 2) { service.search(client, "dragon", 1) }
            model.leavePage()
            model.search("dragon", immediate = true)
            advanceUntilIdle()
            coVerify(exactly = 3) { service.search(client, "dragon", 1) }
        }

    @Test
    fun `a new sign-in of the same profile repeats the search once on the new session`() =
        runTest(dispatcher) {
            // During the typing pause
            model.search("dragon")
            runCurrent()
            val second = mockk<SeerrApiClient>()
            every { service.api } returns second
            advanceUntilIdle()
            coVerify(exactly = 1) { service.search(any(), any(), any()) }
            coVerify(exactly = 1) { service.search(second, "dragon", 1) }
            assertTrue(model.seerrResults.value is SearchResult.SuccessSeerr)

            // While the old session's answer is on its way: that answer is not shown
            val third = mockk<SeerrApiClient>()
            coEvery { service.search(second, "shrek", 1) } coAnswers {
                delay(1_000L)
                error("Signed out")
            }
            model.search("shrek", immediate = true)
            runCurrent()
            every { service.api } returns third
            advanceUntilIdle()
            coVerify(exactly = 1) { service.search(third, "shrek", 1) }
            assertTrue(model.seerrResults.value is SearchResult.SuccessSeerr)
            // The result belongs to the new session, so submitting it again changes nothing
            model.search("shrek", immediate = true)
            advanceUntilIdle()
            coVerify(exactly = 1) { service.search(third, "shrek", 1) }

            // The session keeps changing: only one repeat
            val sessions = List(3) { mockk<SeerrApiClient>() }
            var signIns = 0
            every { service.api } answers { sessions[signIns] }
            coEvery { service.search(any(), "jaws", 1) } answers {
                signIns++
                emptyList()
            }
            model.search("jaws", immediate = true)
            advanceUntilIdle()
            coVerify(exactly = 2) { service.search(any(), "jaws", 1) }
            assertTrue(model.seerrResults.value is SearchResult.Error)
        }

    @Test
    fun `an old edit is dropped if the Requests client changes to another profile during the delay or the response`() =
        runTest(dispatcher) {
            model.search("dragon")
            runCurrent()
            every { service.api } returns mockk()
            member = member.copy(rowId = 2, id = UUID.randomUUID())
            advanceUntilIdle()
            coVerify(exactly = 0) { service.search(any(), any(), any()) }
            assertTrue(model.seerrResults.value is SearchResult.Error)
            assertEquals("dragon", model.currentQuery)
            coEvery { service.search(any(), "dragon", 1) } coAnswers {
                delay(1_000L)
                emptyList()
            }
            model.search("dragon", immediate = true)
            runCurrent()
            every { service.api } returns mockk()
            member = member.copy(rowId = 3, id = UUID.randomUUID())
            advanceUntilIdle()
            assertTrue(model.seerrResults.value is SearchResult.Error)
            assertEquals("dragon", model.currentQuery)
            model.search("dragon", immediate = true)
            advanceUntilIdle()
            coVerify(exactly = 2) { service.search(any(), "dragon", 1) }
            assertTrue(model.seerrResults.value is SearchResult.SuccessSeerr)
        }

    @Test
    fun `one letter titles require explicit submission and blank titles never search`() =
        runTest(dispatcher) {
            model.search("V")
            advanceUntilIdle()
            assertEquals(SearchResult.NoQuery, model.seerrResults.value)
            model.search("V", immediate = true)
            runCurrent()
            model.search(" V ", immediate = true)
            advanceUntilIdle()
            coVerify(exactly = 1) { service.search(any(), "V", 1) }
            model.search("  ", immediate = true)
            advanceUntilIdle()
            assertEquals(SearchResult.NoQuery, model.seerrResults.value)
            coVerify(exactly = 1) { service.search(any(), any(), any()) }
        }

    @Test
    fun `editing cancels an active request before the next typing delay`() =
        runTest(dispatcher) {
            var cancelled = false
            coEvery { service.search(any(), "old", 1) } coAnswers {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
            model.search("old", immediate = true)
            runCurrent()
            model.search("new")
            runCurrent()
            assertTrue(cancelled)
            coVerify(exactly = 0) { service.search(any(), "new", 1) }
            advanceUntilIdle()
            coVerify(exactly = 1) { service.search(any(), "new", 1) }
        }

    @Test
    fun `late results cannot replace a cleared query`() =
        runTest(dispatcher) {
            coEvery { service.search(any(), "old", 1) } coAnswers {
                withContext(NonCancellable) { delay(1_000) }
                emptyList()
            }
            model.search("old", immediate = true)
            runCurrent()
            model.search("")
            advanceUntilIdle()
            assertEquals(SearchResult.NoQuery, model.seerrResults.value)
        }

    @Test
    fun `late failures cannot replace the latest results`() =
        runTest(dispatcher) {
            coEvery { service.search(any(), "old", 1) } coAnswers {
                withContext(NonCancellable) { delay(1_000) }
                error("Old request failed")
            }
            model.search("old", immediate = true)
            runCurrent()
            model.search("new", immediate = true)
            advanceUntilIdle()
            assertTrue(model.seerrResults.value is SearchResult.SuccessSeerr)
            assertEquals("new", model.currentQuery)
        }

    @Test
    fun `failed query can be retried explicitly without automatic retries`() =
        runTest(dispatcher) {
            coEvery { service.search(any(), "dragon", 1) } throws IllegalStateException("Unavailable")
            model.search("dragon", immediate = true)
            advanceUntilIdle()
            assertTrue(model.seerrResults.value is SearchResult.Error)
            coVerify(exactly = 1) { service.search(any(), "dragon", 1) }
            coEvery { service.search(any(), "dragon", 1) } returns emptyList()
            model.search("dragon", immediate = true)
            advanceUntilIdle()
            assertTrue(model.seerrResults.value is SearchResult.SuccessSeerr)
            coVerify(exactly = 2) { service.search(any(), "dragon", 1) }
        }

    @Test
    fun `filters before building cards and retains movie and TV with the same ID`() =
        runTest(dispatcher) {
            val movie = SeerrSearchResult(id = 1, mediaType = "movie", title = "Movie")
            val tv = SeerrSearchResult(id = 1, mediaType = "tv", name = "Series")
            val person = SeerrSearchResult(id = 2, mediaType = "person")
            val movieCard = mockk<DiscoverItem>()
            val tvCard = mockk<DiscoverItem>()
            coEvery { service.search(any(), any(), any()) } returns listOf(movie, person, tv, movie)
            coEvery { service.createDiscoverItem(movie) } returns movieCard
            coEvery { service.createDiscoverItem(tv) } returns tvCard
            model.search("dragon", immediate = true)
            advanceUntilIdle()
            assertEquals(
                listOf(movieCard, tvCard),
                (model.seerrResults.value as SearchResult.SuccessSeerr).items,
            )
            coVerify(exactly = 0) { service.createDiscoverItem(person) }
            coVerify(exactly = 1) { service.createDiscoverItem(movie) }
        }
}
