package com.github.damontecres.wholphin.ui.search

import android.app.Application
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModelStore
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.services.KeyValueService
import com.github.damontecres.wholphin.services.NavDrawerItemState
import com.github.damontecres.wholphin.services.NavDrawerService
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.SearchIndexService
import com.github.damontecres.wholphin.services.SearchLookupService
import com.github.damontecres.wholphin.services.SearchPage
import com.github.damontecres.wholphin.services.SeerrService
import com.github.damontecres.wholphin.ui.DEFAULT_PAGE_SIZE
import com.github.damontecres.wholphin.ui.main.settings.Library
import com.github.damontecres.wholphin.util.FuzzySearch
import com.github.damontecres.wholphin.util.WholphinDispatchers
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class SearchViewModelsTest {
    private val dispatcher = StandardTestDispatcher()
    private val oldIO = WholphinDispatchers.IO
    private val oldDefault = WholphinDispatchers.Default
    private val store = ViewModelStore()
    private val member =
        JellyfinUser(id = UUID.randomUUID(), serverId = UUID.randomUUID(), name = null, accessToken = null, policyState = PolicyState.ADULT)
    private val epoch = MutableStateFlow(7L)
    private val titles = MutableStateFlow<SearchIndexService.Index?>(null)
    private val repository = mockk<ServerRepository>()
    private val lookups = mockk<SearchLookupService>()
    private val discover = mockk<SeerrService>()

    @Before
    fun setup() {
        assumeTrue(PerfFeatures.search)
        Dispatchers.setMain(dispatcher)
        WholphinDispatchers.IO = dispatcher
        WholphinDispatchers.Default = dispatcher
        every { repository.currentUser } returns member
        every { repository.sessionEpoch } returns epoch
        every { repository.currentUserDto } returns
            mockk {
                every { id } returns member.id
                every { policy } returns mockk { every { maxParentalRating } returns null }
            }
        every { discover.active } returns MutableStateFlow(true)
    }

    @After
    fun cleanup() {
        store.clear()
        Dispatchers.resetMain()
        WholphinDispatchers.IO = oldIO
        WholphinDispatchers.Default = oldDefault
    }

    private fun item(
        name: String,
        type: BaseItemKind = BaseItemKind.MOVIE,
    ) = BaseItem(BaseItemDto(id = UUID.randomUUID(), name = name, type = type))

    private fun indexOf(vararg items: BaseItem) =
        SearchIndexService.Index(
            member.serverId,
            member.id,
            setOf(BaseItemKind.MOVIE),
            0,
            items.map { FuzzySearch.Entry(it.id, it.name!!, it.type, null) },
        )

    private fun librarySearch(): SearchViewModel {
        val movies = Library(UUID.randomUUID(), "Movies", BaseItemKind.COLLECTION_FOLDER, CollectionType.MOVIES)
        val nav = mockk<NavDrawerService>()
        every { nav.state } returns MutableStateFlow(NavDrawerItemState(allLibraries = listOf(movies)))
        val index = mockk<SearchIndexService>(relaxed = true)
        every { index.index } returns titles
        val settings = preferencesOf(stringPreferencesKey("${member.id}_searchIncludeDiscover") to "true")
        return SearchViewModel(
            context = mockk(relaxed = true),
            api = mockk(),
            navigationManager = mockk(),
            appPreferences = mockk(),
            seerrService = discover,
            voiceInputManager = mockk(relaxed = true),
            userPreferencesService = mockk(),
            serverRepository = repository,
            favoriteWatchManager = mockk(),
            mediaManagementService = mockk(),
            serverReportService = mockk(),
            keyValueService = KeyValueService(mockk { every { data } returns flowOf(settings) }),
            navDrawerService = nav,
            searchIndexService = index,
            lookups = lookups,
        ).also { store.put("search", it) }
    }

    @Test
    fun `editing shows Searching immediately and typing runs phase 1 IDs before phase 2 term scans`() =
        runTest(dispatcher) {
            val movie = item("Example")
            val hidden = item("Example Hidden")
            val server = CompletableDeferred<SearchPage>()
            val permits = CompletableDeferred<SearchPage>()
            val calls = mutableListOf<GetItemsRequest>()
            coEvery { lookups.items(any(), any()) } coAnswers {
                val request = secondArg<GetItemsRequest>()
                calls += request
                if (request.searchTerm == null) permits.await() else server.await()
            }
            coEvery { discover.search(any(), any()) } coAnswers { awaitCancellation() }
            val model = librarySearch()
            runCurrent()
            model.editing("example")
            // Immediate feedback with ZERO network calls during the typing pause.
            assertEquals(SearchResult.Searching, model.state.value.combinedResults)
            assertTrue(calls.isEmpty())
            launch { model.typed("example", combined = true) { true } }
            advanceTimeBy(94)
            runCurrent()
            assertTrue(calls.isEmpty())
            // The saved index finishes reading at 100 ms: exact match "Example" has no mid-word extension
            // ("Example Hidden" starts a new word), so Phase-1 ID check fires as soon as the scan completes.
            advanceTimeBy(6)
            titles.value = indexOf(hidden, movie)
            runCurrent()
            assertEquals(1, calls.size)
            assertEquals(listOf(movie.id, hidden.id), calls.single().ids)
            assertTrue(calls.all { it.userId == member.id })
            assertEquals(SearchResult.Searching, model.state.value.combinedResults)
            permits.complete(SearchPage(listOf(movie), 1))
            runCurrent()
            assertEquals(SearchResult.Success(listOf(movie)), model.state.value.combinedResults)
            // Phase-2 term scan launches after the brief post-hit paint yield once Phase 1 completes.
            advanceTimeBy(PHASE2_POST_HIT_YIELD_MS)
            runCurrent()
            assertEquals(2, calls.size)
            assertEquals("example", calls.last().searchTerm)
            val other = item("Other")
            server.complete(SearchPage(listOf(other, movie), 2))
            runCurrent()
            assertEquals(SearchResult.Success(listOf(movie, other)), model.state.value.combinedResults)
            assertEquals(2, calls.size)
        }

    @Test
    fun `adaptive typing pause prevents intermediate prefix leaks while firing exact titles at 60 ms`() =
        runTest(dispatcher) {
            val jaws = item("Jaws")
            val jaws2 = item("Jaws 2")
            val car = item("Car")
            val cars = item("Cars")
            titles.value = indexOf(jaws, jaws2, car, cars)
            val calls = mutableListOf<GetItemsRequest>()
            coEvery { lookups.items(any(), any()) } coAnswers {
                val req = secondArg<GetItemsRequest>()
                calls += req
                SearchPage(listOf(jaws), 1)
            }
            coEvery { discover.search(any(), any()) } returns emptyList()
            val model = librarySearch()
            runCurrent()

            // Simulate letter-by-letter typing "j" -> "ja" -> "jaw" -> "jaws" at 160 ms cadence: ZERO prefix leaks!
            for (prefix in listOf("j", "ja", "jaw")) {
                model.editing(prefix)
                val job = launch { model.typed(prefix, combined = true) { true } }
                advanceTimeBy(160)
                runCurrent()
                job.cancel()
            }
            assertTrue("No intermediate prefix should send a network call", calls.isEmpty())

            // Final exact word "jaws" (with word-boundary sequel "Jaws 2") fires at TYPING_EXACT_DELAY_MS (60 ms).
            model.editing("jaws")
            launch { model.typed("jaws", combined = true) { true } }
            advanceTimeBy(TYPING_EXACT_DELAY_MS - 1)
            runCurrent()
            assertTrue(calls.isEmpty())
            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf(jaws.id, jaws2.id), calls.first().ids)

            // Exact title "car" with mid-word extension "Cars" waits 180 ms.
            calls.clear()
            model.editing("car")
            launch { model.typed("car", combined = true) { true } }
            advanceTimeBy(179)
            runCurrent()
            assertTrue(calls.isEmpty())
            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf(car.id, cars.id), calls.first().ids)
        }

    @Test
    fun `Retry asks the server again for a section with only the index matches`() =
        runTest(dispatcher) {
            val movie = item("Example")
            val other = item("Other")
            titles.value = indexOf(movie)
            var down = true
            coEvery { lookups.items(any(), any()) } coAnswers {
                when {
                    secondArg<GetItemsRequest>().searchTerm == null -> SearchPage(listOf(movie), 1)
                    down -> error("unavailable")
                    else -> SearchPage(listOf(other), 1)
                }
            }
            coEvery { discover.search(any(), any()) } returns emptyList()
            val model = librarySearch()
            runCurrent()
            model.search("example", combined = true)
            advanceUntilIdle()
            assertEquals(SearchResult.Success(listOf(movie), incomplete = true), model.state.value.combinedResults)

            down = false
            model.retryFailed()
            advanceUntilIdle()
            assertEquals(SearchResult.Success(listOf(movie, other)), model.state.value.combinedResults)
            // Nothing failed: nothing is asked again
            model.retryFailed()
            advanceUntilIdle()
            coVerify(exactly = 2) { lookups.items(any(), match { it.searchTerm == "example" }) }
        }

    @Test
    fun `a cancelled edit or policy change discards local ranks and a cold index never extends the debounce`() =
        runTest(dispatcher) {
            val movie = item("Example")
            titles.value = indexOf(movie)
            val calls = mutableListOf<GetItemsRequest>()
            coEvery { lookups.items(any(), any()) } coAnswers {
                calls += secondArg<GetItemsRequest>()
                SearchPage(listOf(movie), 1)
            }
            coEvery { discover.search(any(), any()) } returns emptyList()
            val model = librarySearch()
            runCurrent()
            val obsolete = launch { model.typed("exampl", combined = true) { true } }
            advanceTimeBy(100)
            obsolete.cancel()
            launch { model.typed("example", combined = true) { true } }
            advanceTimeBy(TYPING_EXACT_DELAY_MS - 1)
            epoch.value++
            advanceTimeBy(275)
            assertTrue(calls.isEmpty())
            coVerify(exactly = 0) { discover.search(any(), any()) }
            titles.value = null
            launch { model.typed("example", combined = true) { true } }
            advanceTimeBy(TYPING_NON_EXACT_DELAY_MS - 1)
            runCurrent()
            assertTrue(calls.isEmpty())
            advanceTimeBy(1)
            runCurrent()
            assertEquals("example", calls.single().searchTerm)
            assertEquals(SearchResult.Success(listOf(movie)), model.state.value.combinedResults)
        }

    @Test
    fun `a whole-text edit queues the same checks at 16 ms and never waits for a cold index`() =
        runTest(dispatcher) {
            val movie = item("Example")
            val calls = mutableListOf<GetItemsRequest>()
            coEvery { lookups.items(any(), any()) } coAnswers {
                calls += secondArg<GetItemsRequest>()
                SearchPage(listOf(movie), 1)
            }
            coEvery { discover.search(any(), any()) } returns emptyList()
            titles.value = indexOf(movie)
            val model = librarySearch()
            runCurrent()
            // The field cancels the pause on every later edit, before any lookup.
            model.editing("exampel")
            val replaced = launch { model.typed("exampel", combined = true, whole = true) { true } }
            advanceTimeBy(10)
            replaced.cancel()
            model.editing("example")
            launch { model.typed("example", combined = true, whole = true) { true } }
            advanceTimeBy(15)
            runCurrent()
            assertTrue(calls.isEmpty())
            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf(listOf(movie.id)), calls.map { it.ids })
            advanceTimeBy(PHASE2_POST_HIT_YIELD_MS)
            runCurrent()
            assertEquals(listOf(listOf(movie.id), null), calls.map { it.ids })
            assertEquals(listOf(null, "example"), calls.map { it.searchTerm })
            assertTrue(calls.all { it.userId == member.id })
            advanceUntilIdle()
            assertEquals(SearchResult.Success(listOf(movie)), model.state.value.combinedResults)
            assertEquals(2, calls.size)

            calls.clear()
            titles.value = null
            model.editing("other")
            launch { model.typed("other", combined = true, whole = true) { true } }
            advanceTimeBy(16)
            runCurrent()
            assertEquals(listOf("other"), calls.map { it.searchTerm })
        }

    @Test
    fun `a busy ranking worker holds a whole-text edit no longer than the ordinary 275 ms pause`() =
        runTest(dispatcher) {
            val movie = item("Example")
            val calls = mutableListOf<GetItemsRequest>()
            coEvery { lookups.items(any(), any()) } coAnswers {
                val request = secondArg<GetItemsRequest>()
                calls += request
                SearchPage(if (request.searchTerm == null) listOf(movie) else emptyList(), 1)
            }
            coEvery { discover.search(any(), any()) } returns emptyList()
            titles.value = indexOf(movie)
            val model = librarySearch()
            runCurrent()
            val busy = HeldDispatcher()
            WholphinDispatchers.Default = busy
            model.editing("example")
            launch { model.typed("example", combined = true, whole = true) { true } }
            advanceTimeBy(274)
            runCurrent()
            assertTrue(calls.isEmpty())
            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf("example"), calls.map { it.searchTerm })
            busy.release()
            WholphinDispatchers.Default = dispatcher
            advanceUntilIdle()
            assertEquals(listOf(null, listOf(movie.id)), calls.map { it.ids })
            assertEquals(SearchResult.Success(listOf(movie)), model.state.value.combinedResults)
        }

    /** A ranking worker that stays busy until [release]. */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val held = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            held += block
        }

        fun release() {
            while (held.isNotEmpty()) held.removeFirst().run()
        }
    }

    @Test
    fun `a correction cancels slow Requests, joins duplicate submits, and ignores the obsolete response`() =
        runTest(dispatcher) {
            val model = librarySearch()
            runCurrent()
            val latest = item("corrected")
            var cancelled = false
            coEvery { discover.search(any(), any()) } coAnswers {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
            coEvery { lookups.items(any(), any()) } coAnswers {
                if (secondArg<GetItemsRequest>().searchTerm == "old") {
                    withContext(NonCancellable) { delay(500) }
                    SearchPage(listOf(item("old")), 1)
                } else {
                    SearchPage(listOf(latest), 1)
                }
            }
            model.search("old", true)
            runCurrent()
            model.editing("corrected")
            runCurrent()
            assertTrue(cancelled)
            assertEquals(SearchResult.Searching, model.state.value.combinedResults)
            assertEquals(SearchResult.NoQuery, model.state.value.seerrResults)
            model.editing("")
            assertEquals(SearchResult.NoQuery, model.state.value.combinedResults)
            model.search("corrected", true)
            model.search("corrected", true)
            advanceUntilIdle()
            assertEquals(SearchResult.Success(listOf(latest)), model.state.value.combinedResults)
            assertEquals(SearchResult.Searching, model.state.value.seerrResults)
            coVerify(exactly = 2) { lookups.items(any(), any()) }
            val edit = model.state.value.edit
            epoch.value++
            assertFalse(model.isCurrent(edit))
            runCurrent()
            assertEquals(SearchResult.NoQuery, model.state.value.combinedResults)
            assertEquals(SearchResult.NoQuery, model.state.value.seerrResults)
        }

    private fun picker() =
        SearchForViewModel(mockk(), repository, mockk(), mockk(), lookups, BaseItemKind.BOX_SET)
            .also { store.put("picker", it) }

    @Test
    fun `a stale active flag never sends a restricted profile search to Requests`() =
        runTest(dispatcher) {
            assumeTrue(BuildConfig.FLAVOR == "weaselfin")
            every { repository.currentUser } returns member.copy(policyState = PolicyState.KID, maxParentalRating = 10)
            every { repository.currentUserDto } returns null
            coEvery { lookups.items(any(), any()) } returns SearchPage(emptyList(), 0)
            val model = librarySearch()
            runCurrent()
            model.search("example", combined = true)
            runCurrent()
            assertEquals(SearchResult.Success(emptyList(), awaitingIndex = true), model.state.value.combinedResults)
            assertEquals(SearchResult.NoQuery, model.state.value.seerrResults)
            coVerify(exactly = 0) { discover.search(any(), any()) }
        }

    @Test
    fun `picker invalidates immediately, ordinary typing waits 275 ms and old input never crosses profiles`() =
        runTest(dispatcher) {
            coEvery { lookups.items(any(), any()) } returns SearchPage(emptyList(), 0)
            val model = picker()
            runCurrent()
            model.search(BaseItemKind.BOX_SET, "old")
            runCurrent()
            model.typed(this, "new")
            assertEquals(SearchResult.Searching, model.state.value.results)
            advanceTimeBy(274)
            runCurrent()
            coVerify(exactly = 0) { lookups.items(any(), match { it.searchTerm == "new" }) }
            advanceTimeBy(1)
            runCurrent()
            coVerify(exactly = 1) { lookups.items(any(), match { it.searchTerm == "new" }) }
            model.typed(this, "obsolete")
            epoch.value++
            advanceUntilIdle()
            coVerify(exactly = 0) { lookups.items(any(), match { it.searchTerm == "obsolete" }) }
        }

    @Test
    fun `picker follows filtered server offsets and rejects pages and suggestions after an epoch change`() =
        runTest(dispatcher) {
            val model = picker()
            val permitted = item("visible", BaseItemKind.BOX_SET)
            val late = CompletableDeferred<Unit>()
            coEvery { lookups.items(any(), any()) } coAnswers {
                val request = secondArg<GetItemsRequest>()
                when {
                    request.searchTerm == null -> {
                        SearchPage(emptyList(), 0)
                    }

                    request.startIndex == 0 -> {
                        SearchPage(emptyList(), 2 * DEFAULT_PAGE_SIZE + 1)
                    }

                    request.startIndex == DEFAULT_PAGE_SIZE -> {
                        SearchPage(listOf(permitted), 0)
                    }

                    else -> {
                        withContext(NonCancellable) { late.await() }
                        SearchPage(listOf(item("late", BaseItemKind.BOX_SET)), 0)
                    }
                }
            }
            runCurrent()
            model.search(BaseItemKind.BOX_SET, "visible")
            model.search(BaseItemKind.BOX_SET, "visible")
            runCurrent()
            assertEquals(SearchResult.Success(listOf(permitted)), model.state.value.results)
            coVerify(exactly = 4) { lookups.items(any(), any()) }
            every { repository.currentUser } returns null
            epoch.value++
            runCurrent()
            late.complete(Unit)
            runCurrent()
            assertEquals(SearchResult.NoQuery, model.state.value.results)
            assertFalse(model.state.value.recent is SearchResult.Success)
            assertEquals("", model.state.value.query)
        }
}
