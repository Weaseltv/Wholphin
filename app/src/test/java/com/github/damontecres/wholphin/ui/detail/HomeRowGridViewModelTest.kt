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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.UserDto
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun open(preview: List<BaseItem>?): HomeRowGridViewModel {
        val dto = mockk<UserDto> { every { id } returns member.id }
        val repository =
            mockk<ServerRepository> {
                every { currentUser } returns member
                every { currentUserDto } returns dto
                every { sessionEpoch } returns MutableStateFlow(1L)
            }
        val destination = Destination.MoreHomeRow(title, config, preview?.size ?: 0)
        if (preview != null) destination.openingRow = 1L to HomeRowLoadingState.Success(title, preview)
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
            navigationManager = mockk<NavigationManager> { every { backStack } returns mutableListOf(destination) },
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
}
