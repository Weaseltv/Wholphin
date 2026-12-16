package com.github.damontecres.wholphin.test

import com.github.damontecres.wholphin.MainActivityViewModel
import com.github.damontecres.wholphin.data.CurrentUser
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppResumeTest {
    private val dispatcher = StandardTestDispatcher()
    private val repository = mockk<ServerRepository>()
    private val current = MutableStateFlow<CurrentUser?>(null)
    private val epoch = MutableStateFlow(1L)
    private val model =
        MainActivityViewModel(
            context = mockk(),
            preferences = mockk(),
            serverRepository = repository,
            setupNavigationManager = mockk(),
            navigationManager = mockk(),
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
}
