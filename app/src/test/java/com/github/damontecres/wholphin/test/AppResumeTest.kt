package com.github.damontecres.wholphin.test

import com.github.damontecres.wholphin.MainActivityViewModel
import com.github.damontecres.wholphin.data.CurrentUser
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.SetupDestination
import com.github.damontecres.wholphin.services.SetupNavigationManager
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.model.api.BaseItemKind
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class AppResumeTest {
    private val dispatcher = StandardTestDispatcher()
    private val repository = mockk<ServerRepository>()
    private val current = MutableStateFlow<CurrentUser?>(null)
    private val epoch = MutableStateFlow(1L)
    private val movie = Destination.MediaItem(UUID.randomUUID(), BaseItemKind.MOVIE)
    private val navigation =
        mockk<NavigationManager>(relaxed = true) { every { backStack } returns mutableListOf(Destination.Home(), movie) }
    private val setup = mockk<SetupNavigationManager>(relaxed = true)
    private val adult =
        CurrentUser(
            mockk(),
            JellyfinUser(1, UUID.randomUUID(), "test", UUID.randomUUID(), "test", policyState = PolicyState.ADULT),
        )
    private val model =
        MainActivityViewModel(
            context = mockk(),
            preferences = mockk(),
            serverRepository = repository,
            setupNavigationManager = setup,
            navigationManager = navigation,
            savedHome = mockk(relaxed = true),
            backdropService = mockk(),
            appUpgradeHandler = mockk(),
            intentService = mockk(),
            kidSessionGate = mockk(),
            profileChooserLock = mockk(),
        )

    @Before
    fun setUp() {
        WholphinDispatchers.configure(dispatcher)
        every { repository.current } returns current
        every { repository.sessionEpoch } returns epoch
        coEvery { repository.updateUserDto() } returns Unit
    }

    @After
    fun tearDown() {
        WholphinDispatchers.reset()
    }

    @Test
    fun `cold resume does not queue a second lookup behind profile restoration`() =
        runTest(dispatcher) {
            model.appResume()
            current.value = mockk<CurrentUser>()
            advanceUntilIdle()
            coVerify(exactly = 0) { repository.updateUserDto() }
        }

    @Test
    fun `returning to an active profile refreshes its policy`() =
        runTest(dispatcher) {
            current.value = mockk<CurrentUser>()
            model.appResume()
            advanceUntilIdle()
            coVerify(exactly = 1) { repository.updateUserDto() }
        }

    @Test
    fun `a queued refresh cannot cross sessions even for the same profile`() =
        runTest(dispatcher) {
            current.value = mockk<CurrentUser>()
            model.appResume()
            epoch.value++
            advanceUntilIdle()
            coVerify(exactly = 0) { repository.updateUserDto() }
        }

    @Test
    fun `a new rating limit builds the open pages again, and nothing else does`() =
        runTest(dispatcher) {
            current.value = adult
            every { setup.backStack } returns mutableListOf(SetupDestination.AppContent(adult))
            model.appResume()
            advanceUntilIdle()
            verify(exactly = 0) { setup.navigateTo(any()) }

            val limited = adult.copy(user = adult.user.copy(maxParentalRating = 10))
            coEvery { repository.updateUserDto() } answers {
                current.value = limited
                epoch.value++
            }
            model.appResume()
            advanceUntilIdle()
            verify(exactly = 1) { setup.navigateTo(SetupDestination.AppContent(limited)) }
            verify(exactly = 0) { navigation.goBack() }
        }

    @Test
    fun `a new rating limit leaves the player and never opens a profile that is still being chosen`() =
        runTest(dispatcher) {
            current.value = adult
            val limited = adult.copy(user = adult.user.copy(maxParentalRating = 10))
            coEvery { repository.updateUserDto() } answers {
                current.value = limited
                epoch.value++
            }
            every { setup.backStack } returns mutableListOf(SetupDestination.UserList(mockk()))
            model.appResume()
            advanceUntilIdle()
            verify(exactly = 0) { setup.navigateTo(any()) }

            current.value = adult
            every { setup.backStack } returns mutableListOf(SetupDestination.AppContent(adult))
            every { navigation.backStack } returns mutableListOf(Destination.Home(), movie, Destination.Playback(movie.itemId, 0L))
            model.appResume()
            advanceUntilIdle()
            verify(exactly = 1) { navigation.goBack() }
            verify(exactly = 1) { setup.navigateTo(SetupDestination.AppContent(limited)) }
        }
}
