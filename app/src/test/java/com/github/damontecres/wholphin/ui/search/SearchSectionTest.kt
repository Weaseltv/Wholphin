package com.github.damontecres.wholphin.ui.search

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.SearchIndexService
import com.github.damontecres.wholphin.services.SearchLookupService
import com.github.damontecres.wholphin.services.SearchPage
import com.github.damontecres.wholphin.services.SearchProfile
import com.github.damontecres.wholphin.ui.SlimItemFields
import com.github.damontecres.wholphin.util.FuzzySearch
import com.github.damontecres.wholphin.util.WholphinDispatchers
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class SearchSectionTest {
    private val dispatcher = StandardTestDispatcher()
    private val oldDefault = WholphinDispatchers.Default
    private val profile = SearchProfile(1, UUID.randomUUID(), UUID.randomUUID())
    private val lookups = mockk<SearchLookupService>()
    private val types = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES)
    private val movie = item("Example Film", BaseItemKind.MOVIE)
    private val show = item("Example", BaseItemKind.SERIES)
    private val hidden = item("Example Hidden", BaseItemKind.SERIES)
    private val index = MutableStateFlow<SearchIndexService.Index?>(null)
    private val results = mutableListOf<SearchResult>()

    @Before
    fun setUp() {
        WholphinDispatchers.Default = dispatcher
    }

    @After
    fun tearDown() {
        WholphinDispatchers.Default = oldDefault
    }

    private fun item(
        name: String,
        type: BaseItemKind,
    ) = BaseItem(BaseItemDto(id = UUID.randomUUID(), name = name, type = type))

    private fun titles(user: UUID = profile.userId) =
        SearchIndexService.Index(
            profile.serverId,
            user,
            types.toSet(),
            0,
            listOf(movie, show, hidden).map { FuzzySearch.Entry(it.id, it.name!!, it.type, null) },
        )

    private fun section(kinds: List<BaseItemKind> = types) =
        SearchSection(profile, "example", kinds, true, lookups, index) { results += it }

    private fun visible() = (results.last() as SearchResult.Success).items

    @Test
    fun `poster rows limit artwork consistently and mixed results drop overview while coalescing phase 1 IDs`() =
        runTest(dispatcher) {
            val requests = mutableListOf<GetItemsRequest>()
            index.value = titles()
            coEvery { lookups.items(profile, capture(requests)) } returns SearchPage(emptyList(), 0)
            for (kind in types) {
                section(listOf(kind)).run()
                assertEquals(2, requests.size)
                assertEquals(1, requests.count { it.searchTerm == "example" })
                assertEquals(1, requests.count { !it.ids.isNullOrEmpty() })
                for (request in requests) {
                    assertEquals(profile.userId, request.userId)
                    assertEquals(if (PerfFeatures.search) SearchPosterFields else SlimItemFields, request.fields)
                    assertEquals(if (PerfFeatures.search) listOf(ImageType.PRIMARY) else null, request.enableImageTypes)
                    assertEquals(if (PerfFeatures.search) 1 else null, request.imageTypeLimit)
                }
                requests.clear()
            }
            section().run()
            assertEquals(if (PerfFeatures.search) 2 else 3, requests.size)
            val idRequest = requests.first { !it.ids.isNullOrEmpty() }
            val termRequest = requests.single { it.searchTerm == "example" }
            assertEquals(if (PerfFeatures.search) SearchPosterFields else SlimItemFields, idRequest.fields)
            assertEquals(if (PerfFeatures.search) listOf(ImageType.PRIMARY) else null, idRequest.enableImageTypes)
            assertEquals(if (PerfFeatures.search) 1 else null, idRequest.imageTypeLimit)
            assertEquals(if (PerfFeatures.search) SearchItemFields else SlimItemFields, termRequest.fields)
            assertEquals(null, termRequest.enableImageTypes)
            assertEquals(null, termRequest.imageTypeLimit)
            if (PerfFeatures.search) {
                assertFalse(ItemFields.OVERVIEW in termRequest.fields.orEmpty())
                assertFalse(ItemFields.OVERVIEW in idRequest.fields.orEmpty())
            }
        }

    @Test
    fun `adaptive typing pause differentiates short, mid-word, exact and trailing-space queries`() {
        assertEquals(450L, adaptiveSearchDelayMs("j", hasExactTitle = true, hasMidWordExtension = false))
        assertEquals(275L, adaptiveSearchDelayMs("ja", hasExactTitle = true, hasMidWordExtension = false))
        assertEquals(TYPING_EXACT_DELAY_MS, adaptiveSearchDelayMs("jaws", hasExactTitle = true, hasMidWordExtension = false))
        assertEquals(180L, adaptiveSearchDelayMs("car", hasExactTitle = true, hasMidWordExtension = true))
        assertEquals(215L, adaptiveSearchDelayMs("jaw", hasExactTitle = false, hasMidWordExtension = true))
        assertEquals(215L, adaptiveSearchDelayMs("jaws ", hasExactTitle = true, hasMidWordExtension = false))
    }

    @Test
    fun `a focused card follows its ID through insertions and same-size ranking changes`() {
        assertEquals(1, searchSelection(listOf(movie), listOf(show, movie), 0))
        assertEquals(0, searchSelection(listOf(show, movie), listOf(movie, show), 1))
        assertEquals(null, searchSelection(listOf(movie), listOf(show), 0))
    }

    @Test
    fun `only text no single key press can insert takes the shorter whole-edit pause`() {
        // Set into an empty field, replaced outright or pasted onto the end
        assertTrue(isWholeEdit("", "Jaws"))
        assertTrue(isWholeEdit("Jaws", "Shrek"))
        assertTrue(isWholeEdit("Shrek", "Shrek 2"))
        // A key, a key over a selection, a deletion and a one-letter correction keep the ordinary pause
        assertFalse(isWholeEdit("Shre", "Shrek"))
        assertFalse(isWholeEdit("The Jaws", "The X"))
        assertFalse(isWholeEdit("Shrek", "Shre"))
        assertFalse(isWholeEdit("Shrek", ""))
        assertFalse(isWholeEdit("Jaws 2", "Jaws 3"))
        // One emoji is a single key even though it is two UTF-16 units
        assertFalse(isWholeEdit("Up", "Up\uD83D\uDE00"))
        // More typing is likely: an open word break, an active IME composition or a one-letter query
        assertFalse(isWholeEdit("Jaws", "Jaws 2 "))
        assertFalse(isWholeEdit("", "Jaws", composing = true))
        assertFalse(isWholeEdit("", " a"))
        assertFalse(isWholeEdit("", "   "))
    }

    @Test
    fun `a prepared rank respects row filters and becomes invalid on index replacement`() {
        val snapshot = titles()
        val ranked = FuzzySearch.rank(snapshot.entries, "example")
        val prepared = SearchRanking(snapshot, "example", types, ranked)
        assertEquals(ranked, prepared.forSection(snapshot, "example", types))
        assertEquals(listOf(movie.id), prepared.forSection(snapshot, "example", listOf(BaseItemKind.MOVIE))?.all?.map { it.id })
        assertEquals(null, prepared.forSection(snapshot, "another", types))
        assertEquals(null, prepared.forSection(snapshot, "example", types + BaseItemKind.BOX_SET))
        assertEquals(null, prepared.forSection(titles(), "example", types))
        assertEquals(null, prepared.forSection(null, "example", types))
    }

    @Test
    fun `a renamed title in a prepared row shows its new name and titles the server did not return never show`() =
        runTest(dispatcher) {
            val snapshot = titles()
            index.value = snapshot
            val prepared = SearchRanking(snapshot, "example", types, FuzzySearch.rank(snapshot.entries, "example"))
            val renamed = movie.copy(data = movie.data.copy(name = "Changed"))
            val current = item("Another example", BaseItemKind.MOVIE)
            val server = CompletableDeferred<SearchPage>()
            coEvery { lookups.items(profile, any()) } coAnswers {
                val request = secondArg<GetItemsRequest>()
                if (request.searchTerm != null) server.await() else SearchPage(listOf(renamed, show, current), 3)
            }
            launch { section(listOf(BaseItemKind.MOVIE)).run(prepared) }
            runCurrent()
            // Not [show] or [current], which the row's ID check did not ask for
            assertEquals(listOf(renamed), visible())
            assertEquals("Changed", visible().single()?.name)
            coVerify(exactly = 1) { lookups.items(profile, match { it.ids == listOf(movie.id) }) }
            server.complete(SearchPage(listOf(current), 1))
            runCurrent()
            assertEquals(listOf(renamed, current), visible())
            assertEquals(2, results.size)

            results.clear()
            coEvery { lookups.items(profile, any()) } returns SearchPage(emptyList(), 0)
            section(listOf(BaseItemKind.MOVIE)).run(prepared)
            assertTrue(visible().isEmpty())
        }

    @Test
    fun `phase 1 coalesced IDs win immediately before term search and later sources restore rank without duplicates or hidden IDs`() =
        runTest(dispatcher) {
            index.value = titles()
            val server = CompletableDeferred<SearchPage>()
            val ids = CompletableDeferred<SearchPage>()
            val calls = mutableListOf<GetItemsRequest>()
            val other = item("Another film", BaseItemKind.MOVIE)
            coEvery { lookups.items(profile, any()) } coAnswers {
                val request = secondArg<GetItemsRequest>()
                calls += request
                if (request.searchTerm != null) server.await() else ids.await()
            }
            launch { section().run() }
            runCurrent()
            // Phase 1 sends ONLY the coalesced by-ID batch with zero competing term scan.
            assertEquals(1, calls.size)
            assertTrue(calls.single().ids!!.containsAll(listOf(show.id, movie.id, hidden.id)))
            assertTrue(results.isEmpty())
            ids.complete(SearchPage(listOf(movie, show), 2))
            runCurrent()
            // Verified Phase-1 items publish immediately in ranked order and unlock Phase-2 term search.
            assertEquals(listOf(show, movie), visible())
            assertEquals(2, calls.size)
            assertEquals("example", calls.last().searchTerm)
            server.complete(SearchPage(listOf(other, movie, movie), 3))
            runCurrent()
            assertEquals(listOf(show, movie, other), visible())
            assertTrue(results.none { it is SearchResult.Success && hidden in it.items })
        }

    @Test
    fun `a slow phase 1 ID check releases phase 2 term search after the 220 ms guard timeout`() =
        runTest(dispatcher) {
            index.value = titles()
            val ids = CompletableDeferred<SearchPage>()
            val calls = mutableListOf<GetItemsRequest>()
            coEvery { lookups.items(profile, any()) } coAnswers {
                val request = secondArg<GetItemsRequest>()
                calls += request
                if (request.searchTerm != null) SearchPage(listOf(movie), 1) else ids.await()
            }
            launch { section().run() }
            runCurrent()
            assertEquals(1, calls.size)
            advanceTimeBy(PHASE2_GUARD_TIMEOUT_MS - 1)
            runCurrent()
            assertEquals(1, calls.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, calls.size)
            assertEquals("example", calls.last().searchTerm)
            assertEquals(listOf(movie), visible())
            ids.complete(SearchPage(listOf(show, movie), 2))
            runCurrent()
            assertEquals(listOf(show, movie), visible())
        }

    @Test
    fun `cold index never delays server and skips IDs already verified in this query`() =
        runTest(dispatcher) {
            coEvery { lookups.items(profile, any()) } coAnswers {
                val request = secondArg<GetItemsRequest>()
                if (request.searchTerm != null) SearchPage(listOf(movie), 1) else SearchPage(listOf(show), 1)
            }
            launch { section().run() }
            runCurrent()
            assertEquals(listOf(movie), visible())
            index.value = titles(UUID.randomUUID())
            runCurrent()
            coVerify(exactly = 1) { lookups.items(profile, any()) }
            index.value = titles()
            runCurrent()
            coVerify(exactly = 2) { lookups.items(profile, any()) }
            coVerify(exactly = 0) { lookups.items(profile, match { movie.id in it.ids.orEmpty() }) }
            assertEquals(listOf(show, movie), visible())
        }

    @Test
    fun `a failed server search and one failed type cannot erase another verified match`() =
        runTest(dispatcher) {
            index.value = titles()
            coEvery { lookups.items(profile, any()) } coAnswers {
                if (movie.id !in secondArg<GetItemsRequest>().ids.orEmpty()) error("unavailable")
                SearchPage(listOf(movie), 1)
            }
            section().run()
            assertEquals(listOf(movie), visible())
            // The page can say that the server's own matches are missing
            assertTrue((results.last() as SearchResult.Success).incomplete)
        }

    @Test
    fun `a failed combined ID check asks again for each type instead of hiding fuzzy matches`() =
        runTest(dispatcher) {
            index.value = titles()
            coEvery { lookups.items(profile, any()) } coAnswers {
                val request = secondArg<GetItemsRequest>()
                val ids = request.ids.orEmpty()
                when {
                    request.searchTerm != null -> SearchPage(emptyList(), 0)
                    ids.size == 3 -> error("unavailable")
                    else -> SearchPage(listOf(movie, show).filter { it.id in ids }, 1)
                }
            }
            section().run()
            assertEquals(listOf(show, movie), visible())

            // Separate rows share one combined check: each then asks for its own type
            for ((kind, expected) in listOf(BaseItemKind.MOVIE to movie, BaseItemKind.SERIES to show)) {
                results.clear()
                val shared = SearchPhaseCoordinator(profile, "example", types, index.value, null, true, lookups)
                shared.start(this)
                section(listOf(kind)).run(coordinator = shared)
                assertEquals(listOf(expected), visible())
            }
        }

    @Test
    fun `no selected types never makes a catch-all request and filtered matches stay empty`() =
        runTest(dispatcher) {
            section(emptyList()).run()
            assertTrue(visible().isEmpty())
            coVerify(exactly = 0) { lookups.items(any(), any()) }
            index.value = titles()
            coEvery { lookups.items(profile, any()) } returns SearchPage(emptyList(), 0)
            section().run()
            assertTrue(visible().isEmpty())
            assertTrue(results.all { it is SearchResult.Success && it.items.isEmpty() })
        }
}
