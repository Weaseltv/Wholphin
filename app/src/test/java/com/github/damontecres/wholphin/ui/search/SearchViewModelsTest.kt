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
    fun `typing ranks locally and queues fresh ID checks first at 275 ms without waiting on other searches`() =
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
            launch { model.typed("example", combined = true) { true } }
            advanceTimeBy(100)
            // The saved index itself can finish reading during the typing pause.
            titles.value = indexOf(hidden, movie)
            advanceTimeBy(174)
            runCurrent()
            assertTrue(calls.isEmpty())
            assertEquals(SearchResult.NoQuery, model.state.value.combinedResults)
            coVerify(exactly = 0) { discover.search(any(), any()) }
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, calls.size)
            assertEquals(listOf(movie.id, hidden.id), calls.first().ids)
            assertEquals("example", calls.last().searchTerm)
            assertTrue(calls.all { it.userId == member.id })
            assertEquals(SearchResult.Searching, model.state.value.combinedResults)
            permits.complete(SearchPage(listOf(movie), 1))
            runCurrent()
            assertEquals(SearchResult.Success(listOf(movie)), model.state.value.combinedResults)
            val other = item("Other")
            server.complete(SearchPage(listOf(other, movie), 2))
            runCurrent()
            assertEquals(SearchResult.Success(listOf(movie, other)), model.state.value.combinedResults)
            assertEquals(2, calls.size)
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
            advanceTimeBy(100)
            epoch.value++
            advanceTimeBy(275)
            assertTrue(calls.isEmpty())
            coVerify(exactly = 0) { discover.search(any(), any()) }
            titles.value = null
            launch { model.typed("example", combined = true) { true } }
            advanceTimeBy(275)
            runCurrent()
            assertEquals("example", calls.single().searchTerm)
            assertEquals(SearchResult.Success(listOf(movie)), model.state.value.combinedResults)
        }

    @Test
    fun `a whole-text edit queues the same checks at 100 ms and never waits for a cold index`() =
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
            advanceTimeBy(50)
            replaced.cancel()
            model.editing("example")
            launch { model.typed("example", combined = true, whole = true) { true } }
            advanceTimeBy(99)
            runCurrent()
            assertTrue(calls.isEmpty())
            advanceTimeBy(1)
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
            advanceTimeBy(100)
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
