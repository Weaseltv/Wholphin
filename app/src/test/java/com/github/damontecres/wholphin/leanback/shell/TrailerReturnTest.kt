package com.github.damontecres.wholphin.leanback.shell

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.lifecycle.DefaultLifecycleObserver
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.MainActivity
import com.github.damontecres.wholphin.MainActivityViewModel
import com.github.damontecres.wholphin.data.CurrentUser
import com.github.damontecres.wholphin.data.JellyfinServerDao
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinServerUsers
import com.github.damontecres.wholphin.kids.ProfileChooserLock
import com.github.damontecres.wholphin.leanback.PageTestActivity
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.preferences.update
import com.github.damontecres.wholphin.services.IntentService
import com.github.damontecres.wholphin.services.SetupDestination
import com.github.damontecres.wholphin.services.SetupNavigationManager
import com.github.damontecres.wholphin.test.server
import com.github.damontecres.wholphin.test.user
import com.github.damontecres.wholphin.ui.playback.PlayExternalViewModel
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.UUID

/** What a signed-in TV shows once the app comes back, from a trailer (or the external player) and from the background */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
class TrailerReturnTest {
    private enum class Shown { PAGES, PROFILES, SPINNER }

    private val dispatcher = StandardTestDispatcher()
    private val serverId = UUID.randomUUID()
    private lateinit var activity: PageTestActivity

    @Before
    fun setUp() {
        Assume.assumeTrue(BuildConfig.KID_PROFILES_ENABLED)
        WholphinDispatchers.configure(dispatcher)
        activity = PageTestActivity.open()
    }

    @After
    fun tearDown() {
        if (::activity.isInitialized) {
            activity.finish()
            PageTestActivity.reset()
        }
        WholphinDispatchers.reset()
    }

    private fun shownAfterReturn(
        automatic: Boolean,
        profiles: Int = 1,
        pin: String? = null,
        trailer: Boolean = true,
    ): Shown {
        lateinit var shown: Shown
        runTest(dispatcher) {
            val preferences = AppPreferences.getDefaultInstance().update { signInAutomatically = automatic }
            val current = CurrentUser(server(serverId), user(serverId).copy(pin = pin))
            val serverDao =
                mockk<JellyfinServerDao> {
                    every { getUsersFlow(serverId) } returns flowOf(List(profiles) { user(serverId) })
                    every { countUsers(serverId) } returns profiles
                    every { getServer(serverId) } returns JellyfinServerUsers(current.server, emptyList())
                }
            val repository = mockk<ServerRepository>(relaxed = true)
            every { repository.current } returns MutableStateFlow(current)
            every { repository.serverDao } returns serverDao
            val setup = mockk<SetupNavigationManager>(relaxed = true)
            var destination: SetupDestination = SetupDestination.AppContent(current)
            every { setup.navigateTo(any()) } answers { destination = firstArg() }
            val intents = mockk<IntentService>()
            val lock =
                ProfileChooserLock(repository, serverDao, setup, mockk(relaxed = true), { intents }, backgroundScope, dispatcher)
            runCurrent()
            assertEquals(profiles > 1, lock.multiProfile.value)

            // Only what Hilt and onCreate would supply
            val main = MainActivity()
            main.profileChooserLock = lock
            ReflectionHelpers.setField(main, "signInAutomatically", automatic)
            val external = mockk<PlayExternalViewModel> { every { launched } returns MutableStateFlow(false) }
            ReflectionHelpers.setField(main, "playExternalViewModel\$delegate", lazyOf(external))
            val shell =
                AppShell(
                    activity,
                    AppShell.Deps(
                        navigationManager = mockk(relaxed = true),
                        setupNavigationManager = setup,
                        backdropService = mockk(relaxed = true),
                        updateChecker = mockk(relaxed = true),
                        requestStatusRepository = mockk(relaxed = true),
                        coachMarkTour = mockk(relaxed = true),
                        whatsNewService = mockk(relaxed = true),
                        navDrawerService = mockk(relaxed = true),
                        homeSettingsService = mockk(relaxed = true),
                        serverRepository = repository,
                        userPreferences = MutableStateFlow(UserPreferences(preferences, null)),
                        hideContentOnStop = { ReflectionHelpers.callInstanceMethod(main, "hideContentOnStop") },
                        installImageLoader = {},
                    ),
                )
            ReflectionHelpers.setField(shell, "preferences", UserPreferences(preferences, null))
            ReflectionHelpers.setField(shell, "appActive", true)
            val store = mockk<DataStore<AppPreferences>> { every { data } returns flowOf(preferences) }
            val start =
                MainActivityViewModel(
                    activity,
                    store,
                    repository,
                    setup,
                    mockk(relaxed = true),
                    mockk(relaxed = true),
                    mockk(relaxed = true),
                    mockk(relaxed = true),
                    intents,
                    mockk { coEvery { restoreGated(any(), any()) } returns current },
                    lock,
                )

            if (trailer) lock.onTransientLaunch()
            ReflectionHelpers.getField<DefaultLifecycleObserver>(shell, "lifecycleObserver").onStop(activity)
            lock.onActivityStopped(externalPlayer = false)
            start.appStart(null, fromBackground = true, exemptReturn = lock.consumeExemptReturn())
            advanceUntilIdle()

            shown =
                when {
                    destination !is SetupDestination.AppContent -> Shown.PROFILES
                    ReflectionHelpers.getField(shell, "appActive") -> Shown.PAGES
                    else -> Shown.SPINNER
                }
        }
        return shown
    }

    @Test
    fun `a single profile without automatic sign in carries on after a trailer`() {
        assertEquals(Shown.PAGES, shownAfterReturn(automatic = false))
    }

    @Test
    fun `a PIN or several profiles are asked for again after a trailer without automatic sign in`() {
        assertEquals(Shown.PROFILES, shownAfterReturn(automatic = false, pin = "1234"))
        assertEquals(Shown.PROFILES, shownAfterReturn(automatic = false, profiles = 2))
        assertEquals(Shown.PROFILES, shownAfterReturn(automatic = false, profiles = 2, pin = "1234"))
    }

    @Test
    fun `with automatic sign in every profile carries on after a trailer`() {
        assertEquals(Shown.PAGES, shownAfterReturn(automatic = true))
        assertEquals(Shown.PAGES, shownAfterReturn(automatic = true, profiles = 2, pin = "1234"))
    }

    @Test
    fun `an ordinary return keeps asking for the profile`() {
        assertEquals(Shown.PROFILES, shownAfterReturn(automatic = false, trailer = false))
        assertEquals(Shown.PROFILES, shownAfterReturn(automatic = false, profiles = 2, trailer = false))
        assertEquals(Shown.PROFILES, shownAfterReturn(automatic = false, pin = "1234", trailer = false))
        assertEquals(Shown.PROFILES, shownAfterReturn(automatic = true, profiles = 2, trailer = false))
        assertEquals(Shown.PROFILES, shownAfterReturn(automatic = true, pin = "1234", trailer = false))
        assertEquals(Shown.PAGES, shownAfterReturn(automatic = true, trailer = false))
    }
}
