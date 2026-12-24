package com.github.damontecres.wholphin.services

import android.app.Application
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.test.user
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/** Each profile's own language: a profile without one gets the TV's, not the last profile's */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [30])
class UserSwitchLanguageTest {
    private val dispatcher = StandardTestDispatcher()
    private val saved = MutableStateFlow<JellyfinUser?>(null)
    private var locales = LocaleListCompat.getEmptyLocaleList()

    @Before
    fun setUp() {
        WholphinDispatchers.configure(dispatcher)
        mockkStatic(AppCompatDelegate::class)
        every { AppCompatDelegate.getApplicationLocales() } answers { locales }
        every { AppCompatDelegate.setApplicationLocales(any()) } answers { locales = firstArg() }
    }

    @After
    fun tearDown() {
        unmockkStatic(AppCompatDelegate::class)
        WholphinDispatchers.reset()
    }

    @Test
    fun `a profile without a language does not keep the last profile's`() =
        runTest(dispatcher) {
            val activity = Robolectric.buildActivity(AppCompatActivity::class.java).create().get()
            UserSwitchListener(
                context = activity,
                serverRepository =
                    mockk<ServerRepository>(relaxed = true) {
                        every { currentUserFlow } returns saved
                        every { sessionEpoch } returns MutableStateFlow(0L)
                        every { current } returns MutableStateFlow(null)
                    },
                seerrServerRepository = mockk(relaxed = true),
                homeSettingsService =
                    mockk(relaxed = true) {
                        every { currentSettings } returns MutableStateFlow(HomePageResolvedSettings.EMPTY)
                    },
                navigationManager = mockk(relaxed = true),
                setupNavigationManager = mockk(relaxed = true),
                accountAvatars = mockk(relaxed = true),
            )
            val spanish = user(UUID.randomUUID()).copy(uiLanguage = "es")

            saved.value = spanish
            advanceUntilIdle()
            assertEquals("es", locales.toLanguageTags())

            // Back on the chooser: nobody's language to apply, so the screen isn't rebuilt twice
            saved.value = null
            advanceUntilIdle()
            verify(exactly = 1) { AppCompatDelegate.setApplicationLocales(any()) }

            saved.value = user(spanish.serverId).copy(uiLanguage = null)
            advanceUntilIdle()
            assertEquals(LocaleListCompat.getEmptyLocaleList(), locales)
        }
}
