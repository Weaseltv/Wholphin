package com.github.damontecres.wholphin.ui.detail

import android.widget.Toast
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.HomeRowConfig
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.HomeSettingsService
import com.github.damontecres.wholphin.services.NavDrawerItemState
import com.github.damontecres.wholphin.services.NavDrawerService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.ui.main.settings.Library
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.util.StringStringProvider
import com.github.damontecres.wholphin.util.HomeRowLoadingState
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.UserDto
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

/** "View more" opens on the row's own cards while the whole list loads */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeRowGridViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val toast = mockk<Toast>(relaxed = true)
    private val homeSettings = mockk<HomeSettingsService>()
    private val navigation = mockk<NavigationManager>(relaxed = true)
    private val movies = HomeRowConfig.RecentlyAddedCombined(listOf(UUID.randomUUID()), collectionType = CollectionType.MOVIES)
    private val libraryId = UUID.randomUUID()
    private val member = JellyfinUser(1, UUID.randomUUID(), "test", UUID.randomUUID(), "test", policyState = PolicyState.ADULT)
    private val title = StringStringProvider("Genre")
    private val config = HomeRowConfig.RecentlyAdded(libraryId)

    private fun cards(count: Int) = List(count) { BaseItem(BaseItemDto(id = UUID(0, it.toLong()), type = BaseItemKind.MOVIE)) }

    @Before
    fun setup() {
        WholphinDispatchers.configure(dispatcher)
        mockkStatic(Toast::class)
        every { Toast.makeText(any(), any<CharSequence>(), any()) } returns toast
    }

    @After
    fun cleanup() {
        unmockkStatic(Toast::class)
        WholphinDispatchers.reset()
    }

    private fun open(
        preview: List<BaseItem>?,
        config: HomeRowConfig = this.config,
    ): HomeRowGridViewModel {
        val dto = mockk<UserDto> { every { id } returns member.id }
        val repository =
            mockk<ServerRepository> {
                every { currentUser } returns member
                every { currentUserDto } returns dto
                every { sessionEpoch } returns MutableStateFlow(1L)
            }
        val destination = Destination.MoreHomeRow(title, config, preview?.size ?: 0)
        if (preview != null) destination.openingRow = 1L to HomeRowLoadingState.Success(title, preview)
        every { navigation.backStack } returns mutableListOf(destination)
        val library = Library(libraryId, "Movies", BaseItemKind.COLLECTION_FOLDER, CollectionType.MOVIES)
        return HomeRowGridViewModel(
            context = mockk(relaxed = true),
            serverRepository = repository,
            userPreferencesService =
                mockk<UserPreferencesService> {
                    coEvery { getCurrent() } returns UserPreferences(AppPreferences.getDefaultInstance(), null)
                },
            navDrawerService =
                mockk<NavDrawerService> {
                    every { state } returns MutableStateFlow(NavDrawerItemState(allLibraries = listOf(library)))
                },
            homeSettingsService = homeSettings,
            favoriteWatchManager = mockk(),
            backdropService = mockk(),
            navigationManager = navigation,
            themeSongPlayer = mockk(),
            mediaManagementService = mockk(),
            streamChoiceService = mockk(),
            serverReportService = mockk(),
            recentlyAddedShows = mockk(relaxed = true),
            title = title,
            rowConfig = config,
        )
    }

    private fun HomeRowGridViewModel.items() = (state.value.loading as HomeRowLoadingState.Success).items

    @Test
    fun `a list that does not load keeps the row's cards and loads again at their end`() =
        runTest(dispatcher) {
            coEvery {
                homeSettings.fetchDataForRow(any(), any(), any(), any(), any(), any(), any(), any(), any())
            } throws IllegalStateException("offline")
            val preview = cards(24)
            val viewModel = open(preview)
            advanceUntilIdle()
            assertEquals(preview, viewModel.items())
            verify(exactly = 1) { toast.show() }

            viewModel.onPosition(3)
            advanceUntilIdle()
            coVerify(exactly = 1) {
                homeSettings.fetchDataForRow(any(), any(), any(), any(), any(), any(), any(), any(), any())
            }

            val all = cards(80)
            coEvery {
                homeSettings.fetchDataForRow(any(), any(), any(), any(), any(), any(), any(), any(), any())
            } returns HomeRowLoadingState.Success(title, all)
            viewModel.onPosition(23)
            advanceUntilIdle()
            assertEquals(all, viewModel.items())
            assertFalse(viewModel.state.value.opening)
            verify(exactly = 1) { toast.show() }
        }

    @Test
    fun `without cards to keep the error shows`() =
        runTest(dispatcher) {
            coEvery {
                homeSettings.fetchDataForRow(any(), any(), any(), any(), any(), any(), any(), any(), any())
            } throws IllegalStateException("offline")
            val viewModel = open(preview = null)
            advanceUntilIdle()
            assertTrue(viewModel.state.value.loading is HomeRowLoadingState.Error)
        }

    /** What the server has: the newest [all], at most the limit asked for */
    private fun serve(
        all: List<BaseItem>,
        wait: Long = 0,
        failWhole: () -> Boolean = { false },
    ) {
        coEvery {
            homeSettings.fetchDataForRow(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            val limit = arg<Int>(5)
            limits += limit
            if (limit == 1_000) {
                delay(wait)
                if (failWhole()) throw IllegalStateException("offline")
            }
            HomeRowLoadingState.Success(title, all.take(limit))
        }
    }

    private val limits = mutableListOf<Int>()

    @Test
    fun `the first titles show at once and one request adds the rest behind them`() =
        runTest(dispatcher) {
            val all = cards(300)
            serve(all, wait = 5_000)
            val viewModel = open(preview = null, config = movies)
            advanceTimeBy(1_000)
            val first = viewModel.items()
            assertEquals(all.take(60), first)
            assertTrue(viewModel.state.value.incomplete)

            advanceUntilIdle()
            assertEquals(all, viewModel.items())
            first.forEachIndexed { i, item -> assertSame(item, viewModel.items()[i]) }
            assertFalse(viewModel.state.value.incomplete)
            assertEquals(listOf(60, 1_000), limits)
        }

    @Test
    fun `a first answer shorter than its limit is not taken for the end`() =
        runTest(dispatcher) {
            val all = cards(300)
            serve(all)
            // Three dismissed shows, taken out after the server's limit
            coEvery {
                homeSettings.fetchDataForRow(any(), any(), any(), any(), any(), 60, any(), any(), any())
            } returns HomeRowLoadingState.Success(title, all.take(57))
            val viewModel = open(preview = null, config = movies)
            advanceUntilIdle()
            assertEquals(all, viewModel.items())
        }

    @Test
    fun `shown cards keep their place when the whole list differs`() =
        runTest(dispatcher) {
            val show = UUID.randomUUID()
            val episode = BaseItem(BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.EPISODE, seriesId = show))
            val season = BaseItem(BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.SEASON, seriesId = show))
            val all = cards(100)
            serve(all.take(50) + season + all.drop(50))
            coEvery {
                homeSettings.fetchDataForRow(any(), any(), any(), any(), any(), 60, any(), any(), any())
            } returns HomeRowLoadingState.Success(title, all.take(59) + episode)
            val viewModel = open(preview = null, config = movies)
            advanceUntilIdle()
            assertEquals(all.take(59) + episode + all.drop(59), viewModel.items())
        }

    @Test
    fun `the rest failing keeps quiet until the end of the shown titles and then loads again`() =
        runTest(dispatcher) {
            val all = cards(300)
            var offline = true
            serve(all, failWhole = { offline })
            val viewModel = open(preview = null, config = movies)
            advanceTimeBy(100)
            viewModel.onPosition(20)
            advanceUntilIdle()
            assertEquals(60, viewModel.items().size)
            assertTrue(viewModel.state.value.incomplete)
            verify(exactly = 0) { toast.show() }

            viewModel.onPosition(55)
            advanceUntilIdle()
            assertEquals(60, viewModel.items().size)
            verify(exactly = 1) { toast.show() }

            offline = false
            viewModel.onPosition(56)
            advanceUntilIdle()
            assertEquals(all, viewModel.items())
            assertFalse(viewModel.state.value.incomplete)
            assertEquals(listOf(60, 1_000, 1_000, 1_000), limits)
        }

    @Test
    fun `an unreachable server is not asked again by every move and the viewer is told once`() =
        runTest(dispatcher) {
            serve(cards(300), failWhole = { true })
            val viewModel = open(preview = null, config = movies)
            advanceUntilIdle()
            viewModel.onPosition(55)
            advanceTimeBy(100)
            assertEquals(3, limits.size)
            viewModel.onPosition(56)
            viewModel.onPosition(57)
            advanceTimeBy(100)
            assertEquals(3, limits.size)

            advanceTimeBy(5_000)
            viewModel.onPosition(58)
            advanceUntilIdle()
            assertEquals(4, limits.size)
            verify(exactly = 1) { toast.show() }
        }

    @Test
    fun `Random waits for the whole list`() =
        runTest(dispatcher) {
            serve(cards(300), wait = 5_000)
            val viewModel = open(preview = null, config = movies)
            advanceTimeBy(1_000)
            viewModel.onClickRandom()
            viewModel.onClickRandom()
            advanceTimeBy(3_000)
            verify(exactly = 0) { navigation.navigateTo(any()) }
            assertTrue(viewModel.randomWaiting.value)
            advanceUntilIdle()
            assertFalse(viewModel.randomWaiting.value)
            verify(exactly = 1) { navigation.navigateTo(any()) }
        }

    @Test
    fun `a waiting Random does not open over another page`() =
        runTest(dispatcher) {
            serve(cards(300), wait = 5_000)
            val viewModel = open(preview = null, config = movies)
            advanceTimeBy(1_000)
            viewModel.onClickRandom()
            every { navigation.backStack } returns mutableListOf(Destination.Home())
            advanceUntilIdle()
            verify(exactly = 0) { navigation.navigateTo(any()) }
        }
}
