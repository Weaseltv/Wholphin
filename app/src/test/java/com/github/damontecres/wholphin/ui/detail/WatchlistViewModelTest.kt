package com.github.damontecres.wholphin.ui.detail

import androidx.lifecycle.ViewModelStore
import com.github.damontecres.wholphin.data.LibraryDisplayInfoDao
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.GetItemsFilter
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.LibraryDisplayInfo
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.services.FavoriteWatchManager
import com.github.damontecres.wholphin.services.LibraryDisplayInfoCache
import com.github.damontecres.wholphin.ui.components.WatchlistTypeFilters
import com.github.damontecres.wholphin.ui.data.SortAndDirection
import com.github.damontecres.wholphin.ui.successQueryResult
import com.github.damontecres.wholphin.util.DataLoadingState
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.api.UserPolicy
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class WatchlistViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val api = mockk<ApiClient>()
    private val repository = mockk<ServerRepository>()
    private val displayInfo = mockk<LibraryDisplayInfoDao>()
    private val cacheScope = CoroutineScope(SupervisorJob() + dispatcher)
    private val favoriteWatchManager = mockk<FavoriteWatchManager>()
    private val requests = mutableListOf<GetItemsRequest>()
    private var saved: LibraryDisplayInfo? = null
    private val store = ViewModelStore()
    private val user =
        JellyfinUser(rowId = 1, id = UUID.randomUUID(), name = "test member", serverId = UUID.randomUUID(), accessToken = "test-token")

    @Before
    fun setup() {
        WholphinDispatchers.configure(dispatcher)
        every { repository.currentUser } returns user
        every { repository.currentUserDto } returns null
        every { repository.currentServer } returns null
        every { repository.sessionEpoch } returns MutableStateFlow(1L)
        every { displayInfo.getItem(user.rowId, WatchlistViewModel.DISPLAY_ID) } answers { saved }
        every { displayInfo.getItem(user, WatchlistViewModel.DISPLAY_ID) } answers { saved }
        every { displayInfo.saveItem(any()) } answers {
            saved = firstArg()
            1L
        }
        coEvery { favoriteWatchManager.setFavorite(any(), any()) } returns mockk()
        coEvery { favoriteWatchManager.setWatched(any(), any()) } returns mockk()
        mockkObject(GetItemsRequestHandler)
        coEvery { GetItemsRequestHandler.execute(api, any()) } answers {
            requests.add(secondArg())
            successQueryResult(totalRecordCount = 0)
        }
    }

    @After
    fun cleanup() {
        store.clear()
        cacheScope.cancel()
        WholphinDispatchers.reset()
        unmockkObject(GetItemsRequestHandler)
    }

    private fun create(): WatchlistViewModel =
        WatchlistViewModel(
            context = mockk(relaxed = true),
            api = api,
            navigationManager = mockk(relaxed = true),
            serverRepository = repository,
            libraryDisplayInfoCache = LibraryDisplayInfoCache(displayInfo, cacheScope),
            favoriteWatchManager = favoriteWatchManager,
            backdropService = mockk(relaxed = true),
            mediaManagementService = mockk(relaxed = true),
            serverReportService = mockk(relaxed = true),
            filterOptionCache = mockk(relaxed = true),
            homeSettingsService = mockk(relaxed = true),
            navDrawerService =
                mockk(relaxed = true) {
                    every { state } returns
                        MutableStateFlow(
                            com.github.damontecres.wholphin.services
                                .NavDrawerItemState(),
                        )
                },
            kidContentGuard = mockk<KidContentGuard> { coEvery { currentPolicy() } returns null },
        ).also { store.put(UUID.randomUUID().toString(), it) }

    @Test
    fun `ALL MOVIES and SHOWS ask only for watchlisted titles of those types`() =
        runTest(dispatcher) {
            val model = create()
            model.refresh()
            advanceUntilIdle()
            val shows = listOf(BaseItemKind.SERIES, BaseItemKind.SEASON, BaseItemKind.EPISODE)
            val all = requireNotNull(requests.last().includeItemTypes)
            assertTrue(all.containsAll(shows))

            val expected = listOf(all, listOf(BaseItemKind.MOVIE), shows)
            assertEquals(expected.size, WatchlistTypeFilters.size)
            WatchlistTypeFilters.forEachIndexed { index, option ->
                model.onFilterChange(
                    model.state.value.filter
                        .copy(includeItemTypes = option.types),
                    true,
                )
                advanceUntilIdle()
                assertEquals(expected[index], requests.last().includeItemTypes)
            }
            requests.forEach {
                assertEquals(true, it.isFavorite)
                assertEquals(true, it.recursive)
            }
        }

    @Test
    fun `A saved filter can't turn off the watchlist restriction or widen the types`() {
        val request =
            WatchlistViewModel.createRequest(
                GetItemsFilter(favorite = false, includeItemTypes = listOf(BaseItemKind.AUDIO)),
                SortAndDirection.DEFAULT,
            )
        assertEquals(true, request.isFavorite)
        assertEquals(WatchlistViewModel.WatchlistTypes, request.includeItemTypes)
    }

    @Test
    fun `Chosen button and sort are remembered for the next visit`() =
        runTest(dispatcher) {
            val first = create()
            first.refresh()
            advanceUntilIdle()
            first.onFilterChange(GetItemsFilter(includeItemTypes = listOf(BaseItemKind.MOVIE)), true)
            advanceUntilIdle()
            first.onSortChange(
                SortAndDirection(ItemSortBy.DATE_CREATED, SortOrder.DESCENDING),
                true,
                first.state.value.filter,
            )
            advanceUntilIdle()

            val second = create()
            second.refresh()
            advanceUntilIdle()
            assertEquals(listOf(BaseItemKind.MOVIE), second.state.value.filter.includeItemTypes)
            assertEquals(listOf(BaseItemKind.MOVIE), requests.last().includeItemTypes)
            assertEquals(listOf(ItemSortBy.DATE_CREATED), requests.last().sortBy)
        }

    @Test
    fun `Coming back to the page reloads the Watchlist`() =
        runTest(dispatcher) {
            val model = create()
            model.refresh()
            advanceUntilIdle()
            val before = requests.size
            model.refresh()
            advanceUntilIdle()
            assertTrue(requests.size > before)
        }

    @Test
    fun `Remove from Watchlist in the long press menu removes it instead of marking it unwatched`() =
        runTest(dispatcher) {
            val removed = title("Removed")
            val titles = mutableListOf(removed, title("Kept"))
            coEvery { GetItemsRequestHandler.execute(api, any()) } answers { successQueryResult(titles.toList()) }
            coEvery { favoriteWatchManager.setFavorite(removed.id, false) } answers {
                titles.remove(removed)
                mockk()
            }
            val model = create()
            model.refresh()
            advanceUntilIdle()
            assertEquals(listOf("Removed", "Kept"), model.names())
            model.setFavorite(0, removed.id, false)
            advanceUntilIdle()
            assertEquals(listOf("Kept"), model.names())
            coVerify(exactly = 1) { favoriteWatchManager.setFavorite(removed.id, false) }
            coVerify(exactly = 0) { favoriteWatchManager.setWatched(any(), any()) }
        }

    private fun signInAdult() {
        val adult = user.copy(policyState = PolicyState.ADULT)
        val adultPolicy =
            mockk<UserPolicy> {
                every { isDisabled } returns false
                every { maxParentalRating } returns null
                every { enableAllFolders } returns true
            }
        val dto =
            mockk<UserDto> {
                every { id } returns user.id
                every { policy } returns adultPolicy
            }
        every { repository.currentUser } returns adult
        every { repository.currentUserDto } returns dto
    }

    private fun title(name: String) = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.MOVIE, name = name)

    private fun WatchlistViewModel.names() = (state.value.items as DataLoadingState.Success).data.map { it?.name }

    @Test
    fun `Leaving while a button's titles load loads them on the way back`() =
        runTest(dispatcher) {
            signInAdult()
            val movie = title("Movie")
            val show = title("Show")
            coEvery { GetItemsRequestHandler.execute(api, any()) } coAnswers {
                delay(1_000)
                val movies = secondArg<GetItemsRequest>().includeItemTypes == listOf(BaseItemKind.MOVIE)
                successQueryResult(if (movies) listOf(movie) else listOf(movie, show))
            }
            val model = create()
            model.onShown()
            advanceUntilIdle()
            assertTrue(model.isFreshForCurrentSession())

            model.onFilterChange(GetItemsFilter(includeItemTypes = listOf(BaseItemKind.MOVIE)), true)
            testScheduler.advanceTimeBy(500)
            model.pauseOffStack()
            advanceUntilIdle()
            assertFalse(model.isFreshForCurrentSession())

            model.onShown()
            advanceUntilIdle()
            assertEquals(listOf("Movie"), model.names())
            assertEquals(LoadingState.Success, model.state.value.backgroundLoading)
        }

    @Test
    fun `Coming back shows a title added on another device, in the same list and without a spinner`() =
        runTest(dispatcher) {
            signInAdult()
            val titles = mutableListOf(title("First"))
            var asked = 0
            coEvery { GetItemsRequestHandler.execute(api, any()) } answers {
                asked++
                successQueryResult(titles.toList())
            }
            val model = create()
            var now = 1_000_000L
            model.nowMs = { now }
            model.onShown()
            advanceUntilIdle()
            val shown = (model.state.value.items as DataLoadingState.Success).data
            assertEquals(1, asked)

            // Moments later there is nothing to ask
            now += 5_000
            model.onShown()
            advanceUntilIdle()
            assertEquals(1, asked)

            titles.add(0, title("Added on the phone"))
            now += 60_000
            model.onShown()
            assertEquals(LoadingState.Success, model.state.value.backgroundLoading)
            assertEquals(listOf("First"), model.names())
            advanceUntilIdle()
            assertEquals(2, asked)
            assertSame(shown, (model.state.value.items as DataLoadingState.Success).data)
            assertEquals(listOf("Added on the phone", "First"), model.names())
        }

    @Test
    fun `A check that fails keeps the titles shown`() =
        runTest(dispatcher) {
            signInAdult()
            var offline = false
            val first = title("First")
            coEvery { GetItemsRequestHandler.execute(api, any()) } answers {
                if (offline) error("offline")
                successQueryResult(listOf(first))
            }
            val model = create()
            var now = 1_000_000L
            model.nowMs = { now }
            model.onShown()
            advanceUntilIdle()
            offline = true
            now += 60_000
            model.onShown()
            advanceUntilIdle()
            assertEquals(listOf("First"), model.names())
        }

    @Test
    fun `The grid asks for what its version badge needs`() {
        val request = WatchlistViewModel.createRequest(GetItemsFilter(), SortAndDirection.DEFAULT)
        assertTrue(ItemFields.MEDIA_SOURCE_COUNT in request.fields.orEmpty())
    }
}
