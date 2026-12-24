package com.github.damontecres.wholphin.ui.components

import android.widget.Toast
import androidx.lifecycle.ViewModelStore
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.HomeRowViewOptions
import com.github.damontecres.wholphin.data.model.JellyfinServer
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.leanback.library.recommendedPosition
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.HomePagePreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.HomeFreshness
import com.github.damontecres.wholphin.services.NavDrawerItemState
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.RecommendedRowsMemory
import com.github.damontecres.wholphin.services.SavedLibraryRows
import com.github.damontecres.wholphin.services.SuggestionService
import com.github.damontecres.wholphin.services.SuggestionsResource
import com.github.damontecres.wholphin.ui.data.RowColumn
import com.github.damontecres.wholphin.ui.main.settings.Library
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.successQueryResult
import com.github.damontecres.wholphin.ui.successResponse
import com.github.damontecres.wholphin.ui.util.StringStringProvider
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.api.operations.ItemsApi
import org.jellyfin.sdk.api.operations.UserLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class RecommendedNavigationTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val epoch = MutableStateFlow(1L)
    private val server = JellyfinServer(UUID.randomUUID(), "test", "https://media.example", null)
    private var member = JellyfinUser(1, UUID.randomUUID(), "test", server.id, "test", policyState = PolicyState.ADULT)
    private val repository = mockk<ServerRepository>()
    private val api = mockk<ApiClient>()
    private val items = mockk<ItemsApi>()
    private val suggestions = mockk<SuggestionService>()
    private val memory = RecommendedRowsMemory()
    private val requests = mutableListOf<GetItemsRequest>()
    private val movies = UUID.randomUUID()
    private val shows = UUID.randomUUID()
    private val title = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.MOVIE)
    private var now = 0L
    private var beforeResponse: suspend (GetItemsRequest) -> Unit = {}

    @Before
    fun setup() {
        assumeTrue(BuildConfig.FLAVOR == "weaselfin" && PerfFeatures.navigation)
        WholphinDispatchers.configure(dispatcher)
        memory.nanoTime = { now }
        val dto =
            mockk<UserDto> {
                every { id } returns member.id
                every { policy } returns null
            }
        every { repository.currentUserDto } returns dto
        every { repository.currentUser } answers { member }
        every { repository.currentServer } returns server
        every { repository.sessionEpoch } returns epoch
        every { api.itemsApi } returns items
        coEvery { items.getItems(any<GetItemsRequest>()) } coAnswers {
            val request = firstArg<GetItemsRequest>()
            requests += request
            beforeResponse(request)
            successQueryResult(listOf(title))
        }
        every { suggestions.getSuggestionsFlow(any(), any()) } returns flowOf(SuggestionsResource.Success(listOf(BaseItem(title))))
    }

    @After
    fun cleanup() {
        store.clear()
        WholphinDispatchers.reset()
    }

    private fun open(
        id: UUID = movies,
        limit: Int = 10,
    ): RecommendedViewModel {
        val movie = id == movies
        val kind = if (movie) BaseItemKind.MOVIE else BaseItemKind.SERIES
        val type = if (movie) CollectionType.MOVIES else CollectionType.TVSHOWS
        val library = Library(id, if (movie) "Movies" else "TV Shows", BaseItemKind.COLLECTION_FOLDER, type)
        val drawerState = MutableStateFlow(NavDrawerItemState(allLibraries = listOf(library)))
        val prefs = AppPreferences.newBuilder().setHomePagePreferences(HomePagePreferences.newBuilder().setMaxItemsPerRow(limit)).build()
        val model =
            RecommendedViewModel(
                context = mockk(relaxed = true),
                api = api,
                serverRepository = repository,
                navigationManager = mockk(),
                userPreferencesService = mockk(),
                favoriteWatchManager = mockk(),
                backdropService = mockk(),
                mediaManagementService = mockk(),
                suggestionService = suggestions,
                justWatchRowService = mockk(),
                streamingOrderService = mockk { coEvery { sort(any(), any()) } returns emptyList() },
                streamingServices = mockk { coEvery { get(any(), any(), any()) } returns emptyList() },
                rowsMemory = memory,
                savedLibraryRows =
                    mockk<SavedLibraryRows>(relaxed = true) {
                        coEvery { read(any(), any(), any(), any(), any()) } returns null
                    },
                drawer = mockk { every { state } returns drawerState },
                kidContentGuard = mockk { coEvery { currentPolicy() } returns null },
                serverReportService = mockk(),
                parentId = id,
                suggestionsType = kind,
                recommendedRows = if (movie) recommendedMovieRows(id) else recommendedTvShowRows(id, false),
                viewOptions = HomeRowViewOptions(),
                serviceTop10Type = kind,
            )
        store.put("library", model)
        model.init(UserPreferences(prefs, null))
        return model
    }

    @Test
    fun `switching libraries reuses verified rows without renewing their age`() =
        runTest(dispatcher) {
            val first = open()
            advanceUntilIdle()
            first.approaching(1, 0)
            open(shows)
            advanceUntilIdle()
            now = 29_000_000_000L
            val restored = open()
            advanceUntilIdle()
            assertEquals(RowColumn(1, 0), restored.savedPosition())
            assertEquals(listOf(movies, movies, shows, shows), requests.map { it.parentId })
            verify(exactly = 1) { suggestions.getSuggestionsFlow(movies, BaseItemKind.MOVIE) }
            now = 30_000_000_000L
            open()
            advanceUntilIdle()
            assertEquals(6, requests.size)
            HomeFreshness.changed()
            open()
            advanceUntilIdle()
            assertEquals(8, requests.size)
            open(limit = 15)
            advanceUntilIdle()
            assertEquals(listOf(15, 15), requests.drop(8).map { it.limit })
        }

    @Test
    fun `a retained library view within thirty seconds returns synchronously without refetching`() =
        runTest(dispatcher) {
            val model = open()
            advanceUntilIdle()
            val initial = model.state.value
            assertEquals(2, requests.size)
            model.pauseOffStack()
            now = RecommendedRowsMemory.REUSE_NANOS - 1L
            assertTrue(model.canReuseFromMenu(initial))
            val prefs = AppPreferences.newBuilder().setHomePagePreferences(HomePagePreferences.newBuilder().setMaxItemsPerRow(10)).build()
            model.init(UserPreferences(prefs, null))
            advanceUntilIdle()
            assertEquals(initial, model.state.value)
            assertEquals(2, requests.size)
        }

    @Test
    fun `a retained library view rechecks expired rows at thirty seconds`() =
        runTest(dispatcher) {
            val model = open()
            advanceUntilIdle()
            val initial = model.state.value
            assertEquals(2, requests.size)
            model.pauseOffStack()
            now = RecommendedRowsMemory.REUSE_NANOS
            assertTrue(model.canReuseFromMenu(initial))
            val prefs = AppPreferences.newBuilder().setHomePagePreferences(HomePagePreferences.newBuilder().setMaxItemsPerRow(10)).build()
            model.init(UserPreferences(prefs, null))
            assertEquals(initial, model.state.value)
            advanceUntilIdle()
            assertEquals(4, requests.size)
            assertTrue(model.canReuseFromMenu(model.state.value))
        }

    @Test
    fun `drawer reuse requires the displayed rows and their original adult session to remain fresh`() =
        runTest(dispatcher) {
            val model = open()
            assertFalse(model.canReuseFromMenu(model.state.value))
            advanceUntilIdle()
            val displayed = model.state.value
            assertTrue(model.canReuseFromMenu(displayed))
            val owner = member
            member = owner.copy(policyState = PolicyState.KID)
            assertFalse(model.canReuseFromMenu(displayed))
            member = owner.copy(accessToken = null)
            assertFalse(model.canReuseFromMenu(displayed))
            member = owner
            val changed = (displayed.rows.first() as HomeRowLoadingState.Success).copy(items = listOf(BaseItem(title.copy(id = shows))))
            assertFalse(model.canReuseFromMenu(displayed.copy(rows = listOf(changed))))
            now = RecommendedRowsMemory.REUSE_NANOS - 1
            assertTrue(model.canReuseFromMenu(displayed))
            now++
            assertTrue(model.canReuseFromMenu(displayed))
            now = RecommendedRowsMemory.KEEP_VIEW_NANOS
            assertFalse(model.canReuseFromMenu(displayed))
            val reopened = open()
            advanceUntilIdle()
            assertTrue(reopened.canReuseFromMenu(reopened.state.value))
            HomeFreshness.changed()
            assertFalse(reopened.canReuseFromMenu(reopened.state.value))
            val refreshed = open()
            advanceUntilIdle()
            assertTrue(refreshed.canReuseFromMenu(refreshed.state.value))
            epoch.value++
            assertFalse(refreshed.canReuseFromMenu(refreshed.state.value))
        }

    @Test
    fun `an interrupted row retries while its completed sibling is reused`() =
        runTest(dispatcher) {
            val wait = CompletableDeferred<Unit>()
            beforeResponse = { if (it.sortBy?.first() == ItemSortBy.PREMIERE_DATE) wait.await() }
            open()
            runCurrent()
            assertEquals(2, requests.size)
            beforeResponse = {}
            val reopened = open()
            advanceUntilIdle()
            assertEquals(3, requests.size)
            assertEquals(ItemSortBy.PREMIERE_DATE, requests.last().sortBy?.first())
            assertEquals(LoadingState.Success, reopened.state.value.loading)
        }

    @Test
    fun `remote Play checks stale progress and refuses an unexpected title`() =
        runTest(dispatcher) {
            val detail = mockk<UserLibraryApi>()
            every { api.userLibraryApi } returns detail
            val model = open()
            advanceUntilIdle()
            val selected = BaseItem(title)
            assertEquals(Destination.Playback(title.id, 0L), model.playbackFor(0, selected))
            coVerify(exactly = 0) { detail.getItem(title.id) }
            HomeFreshness.changed()
            val progress =
                UserItemDataDto(
                    playbackPositionTicks = 150_000_000L,
                    playCount = 0,
                    isFavorite = false,
                    played = false,
                    key = "test",
                    itemId = title.id,
                )
            coEvery { detail.getItem(title.id) } returns successResponse(title.copy(userData = progress))
            assertEquals(Destination.Playback(title.id, 15_000L), model.playbackFor(0, selected))
            coEvery { detail.getItem(title.id) } returns successResponse(title.copy(id = UUID.randomUUID()))
            assertEquals(null, model.playbackFor(0, selected))
        }

    @Test
    fun `rows ask for the version count their View more grid shows`() =
        runTest(dispatcher) {
            open()
            advanceUntilIdle()
            assertTrue(requests.isNotEmpty())
            assertTrue(requests.all { ItemFields.MEDIA_SOURCE_COUNT in it.fields.orEmpty() })
        }

    @Test
    fun `saved rows stay when the server does not answer and the viewer is told once`() =
        runTest(dispatcher) {
            val toast = mockk<Toast>(relaxed = true)
            mockkStatic(Toast::class)
            try {
                every { Toast.makeText(any(), any<CharSequence>(), any()) } returns toast
                val shown = open()
                advanceUntilIdle()
                now = 31_000_000_000L
                beforeResponse = { throw IllegalStateException("offline") }
                val reopened = open()
                advanceUntilIdle()
                assertEquals(LoadingState.Success, reopened.state.value.loading)
                assertEquals(shown.state.value.rows, reopened.state.value.rows)
                verify(exactly = 1) { toast.show() }
            } finally {
                unmockkStatic(Toast::class)
            }
        }

    @Test
    fun `denied refresh discards the old page and prevents a sibling from restoring it`() =
        runTest(dispatcher) {
            open()
            advanceUntilIdle()
            now = 31_000_000_000L
            beforeResponse = { throw InvalidStatusException(401) }
            val denied = open()
            advanceUntilIdle()
            assertTrue(denied.state.value.loading is LoadingState.Error)
            assertTrue(
                denied.state.value.rows
                    .isEmpty(),
            )
            assertFalse(denied.canReuseFromMenu(denied.state.value))
            val wait = CompletableDeferred<Unit>()
            beforeResponse = { wait.await() }
            every { suggestions.getSuggestionsFlow(any(), any()) } returns flowOf(SuggestionsResource.Loading)
            val retried = open()
            runCurrent()
            assertFalse(retried.state.value.loading == LoadingState.Success)
            wait.complete(Unit)
            advanceUntilIdle()
            assertEquals(LoadingState.Success, retried.state.value.loading)
        }

    @Test
    fun `one refused row loses its titles and leaves the others alone`() =
        runTest(dispatcher) {
            val shown = open()
            advanceUntilIdle()
            val rows = shown.state.value.rows.size
            now = 31_000_000_000L
            beforeResponse = { if (it.sortBy == listOf(ItemSortBy.DATE_CREATED)) throw InvalidStatusException(403) }
            val reopened = open()
            advanceUntilIdle()
            assertEquals(LoadingState.Success, reopened.state.value.loading)
            assertEquals(rows, reopened.state.value.rows.size)
            assertEquals(
                1,
                reopened.state.value.rows
                    .count { it is HomeRowLoadingState.Error },
            )
            assertEquals(
                rows - 1,
                reopened.state.value.rows
                    .count { it is HomeRowLoadingState.Success },
            )
        }

    @Test
    fun `new epochs and unknown or restricted profiles never restore adult titles`() =
        runTest(dispatcher) {
            assumeTrue(BuildConfig.KID_PROFILES_ENABLED)
            val adult = open()
            advanceUntilIdle()
            val wait = CompletableDeferred<Unit>()
            beforeResponse = { wait.await() }
            every { suggestions.getSuggestionsFlow(any(), any()) } returns flowOf(SuggestionsResource.Loading)
            // Hold the epoch constant first to exercise the independent role check, even during a session handoff.
            for (policy in listOf(PolicyState.UNKNOWN, PolicyState.KID)) {
                member = member.copy(policyState = policy)
                assertFalse(adult.currentSession)
                val next = open()
                runCurrent()
                assertFalse(next.state.value.loading == LoadingState.Success)
            }
            member = member.copy(policyState = PolicyState.ADULT)
            epoch.value++
            val next = open()
            runCurrent()
            assertFalse(next.state.value.loading == LoadingState.Success)
            epoch.value++
            wait.complete(Unit)
            advanceUntilIdle()
            assertTrue(
                next.state.value.rows
                    .isEmpty(),
            )
            assertEquals(8, requests.size)
        }

    @Test
    fun `service reuse checks code and lookahead skips completed empty rows`() {
        val name = StringStringProvider("service")
        val ready = HomeRowLoadingState.Success(name, listOf(BaseItem(title)))
        val page = RecommendedRowsMemory.Page(listOf(ready), true, mapOf(0 to RecommendedRowsMemory.VerifiedRow(0, 3, "one")))
        assertTrue(page.reusable(0, 1, 3, "one"))
        assertFalse(page.reusable(0, 1, 3, "two"))
        val rows = List(4) { ready } + ready.copy(items = emptyList()) + HomeRowLoadingState.Loading(name)
        assertTrue(serviceRowInReach(rows, 0, 5))
        assertFalse(serviceRowInReach(rows, 0, 6))
        assertTrue(serviceRowInReach(rows, 1, 6))
    }

    @Test
    fun `selection follows a moved title then the nearest surviving card or populated row`() {
        val first = BaseItem(title)
        val second = BaseItem(title.copy(id = UUID.randomUUID()))
        val original = HomeRowLoadingState.Success(StringStringProvider("new"), listOf(first, second))
        val reordered = original.copy(items = listOf(second, first))
        val other = original.copy(title = StringStringProvider("other"))
        val loading = HomeRowLoadingState.Loading(StringStringProvider("pending"))
        assertEquals(RowColumn(0, 0), recommendedPosition(listOf(original), listOf(reordered), RowColumn(0, 1)))
        assertEquals(RowColumn(0, 0), recommendedPosition(listOf(original), listOf(original.copy(items = listOf(first))), RowColumn(0, 1)))
        assertEquals(
            RowColumn(2, 0),
            recommendedPosition(listOf(original), listOf(original.copy(items = emptyList()), loading, other), RowColumn(0, 1)),
        )
        assertEquals(RowColumn(1, 1), recommendedPosition(listOf(original), listOf(other, original), RowColumn(0, 1)))
    }
}
