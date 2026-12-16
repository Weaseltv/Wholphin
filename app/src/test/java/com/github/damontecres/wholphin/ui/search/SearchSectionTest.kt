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
    fun `poster rows limit artwork consistently and mixed results keep their full fields`() =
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
                    assertEquals(if (PerfFeatures.search) SlimItemFields - ItemFields.SORT_NAME else SlimItemFields, request.fields)
                    assertEquals(if (PerfFeatures.search) listOf(ImageType.PRIMARY) else null, request.enableImageTypes)
                    assertEquals(if (PerfFeatures.search) 1 else null, request.imageTypeLimit)
                }
                requests.clear()
            }
            section().run()
            assertEquals(3, requests.size)
            assertTrue(requests.all { it.fields == SlimItemFields && it.enableImageTypes == null && it.imageTypeLimit == null })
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
    fun `renamed or unreturned titles in a prepared row never show and a slower term can still supply a match`() =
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
            assertTrue(results.isEmpty())
            coVerify(exactly = 1) { lookups.items(profile, match { it.ids == listOf(movie.id) }) }
            server.complete(SearchPage(listOf(current), 1))
            runCurrent()
            assertEquals(listOf(current), visible())
            assertEquals(1, results.size)
        }

    @Test
    fun `first verified type wins immediately and later sources restore rank without duplicates or hidden IDs`() =
        runTest(dispatcher) {
            index.value = titles()
            val server = CompletableDeferred<SearchPage>()
            val series = CompletableDeferred<SearchPage>()
            val other = item("Another film", BaseItemKind.MOVIE)
            coEvery { lookups.items(profile, any()) } coAnswers {
                val request = secondArg<GetItemsRequest>()
                when {
                    request.searchTerm != null -> server.await()
                    movie.id in request.ids.orEmpty() -> SearchPage(listOf(movie), 1)
                    else -> series.await()
                }
            }
            launch { section().run() }
            runCurrent()
            assertEquals(listOf(movie), visible())
            server.complete(SearchPage(listOf(other, movie, movie), 3))
            runCurrent()
            assertEquals(listOf(movie, other), visible())
            series.complete(SearchPage(listOf(show), 1))
            runCurrent()
            assertEquals(listOf(show, movie, other), visible())
            assertTrue(results.none { it is SearchResult.Success && hidden in it.items })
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
