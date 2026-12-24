package com.github.damontecres.wholphin.services

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.media3.common.Player
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.InterfacePreferences
import com.github.damontecres.wholphin.preferences.ThemeSongVolume
import com.github.damontecres.wholphin.ui.successResponse
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.universalAudioApi
import org.jellyfin.sdk.api.operations.LibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ThemeMediaResult
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class ThemeSongPlayerTest {
    private val dispatcher = StandardTestDispatcher()
    private val library = mockk<LibraryApi>()
    private val player = mockk<Player>(relaxed = true)
    private val movieA = UUID.randomUUID()
    private val movieB = UUID.randomUUID()
    private val pageA = Any()
    private val pageB = Any()
    private lateinit var themes: ThemeSongPlayer

    @Before
    fun setUp() {
        WholphinDispatchers.configure(dispatcher)
        val api = mockk<ApiClient>()
        every { api.libraryApi } returns library
        every { api.universalAudioApi } returns mockk(relaxed = true)
        coEvery { library.getThemeSongs(any(), any(), any(), any(), any()) } returns songs(1)
        val preferences = mockk<DataStore<AppPreferences>>()
        every { preferences.data } returns
            flowOf(
                AppPreferences
                    .newBuilder()
                    .setInterfacePreferences(InterfacePreferences.newBuilder().setPlayThemeSongs(ThemeSongVolume.MEDIUM))
                    .build(),
            )
        val guard = mockk<KidContentGuard>()
        coEvery { guard.currentPolicy() } returns null
        coEvery { guard.playbackPermit(any(), any()) } returns KidContentGuard.PlaybackPermit(movieA, 1L)
        every { guard.isCurrent(any()) } returns true
        themes =
            ThemeSongPlayer(
                context = RuntimeEnvironment.getApplication(),
                authOkHttpClient = mockk(),
                api = api,
                scope = CoroutineScope(dispatcher),
                preferences = preferences,
                kidContentGuard = guard,
            ).also { it.createPlayer = { player } }
    }

    @After
    fun tearDown() {
        WholphinDispatchers.reset()
    }

    private fun songs(count: Int) =
        successResponse(
            ThemeMediaResult(
                items = List(count) { BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.AUDIO) },
                totalRecordCount = count,
                startIndex = 0,
                ownerId = UUID.randomUUID(),
            ),
        )

    @Test
    fun `a kept page that expires later leaves the next page's song playing`() =
        runTest(dispatcher) {
            themes.playThemeFor(movieA, pageA)
            advanceUntilIdle()
            themes.stop(pageA)
            advanceUntilIdle()
            themes.playThemeFor(movieB, pageB)
            advanceUntilIdle()
            verify(exactly = 2) { player.play() }
            clearMocks(player, answers = false)
            // Page A was kept after Back and is destroyed now
            themes.stop(pageA)
            advanceUntilIdle()
            verify(exactly = 0) { player.stop() }
            themes.stop(pageB)
            advanceUntilIdle()
            verify(exactly = 1) { player.stop() }
        }

    @Test
    fun `a page without a theme song does not take over the song of the page before`() =
        runTest(dispatcher) {
            themes.playThemeFor(movieA, pageA)
            advanceUntilIdle()
            clearMocks(player, answers = false)
            coEvery { library.getThemeSongs(any(), any(), any(), any(), any()) } returns songs(0)
            themes.playThemeFor(movieB, pageB)
            advanceUntilIdle()
            verify(exactly = 1) { player.stop() }
            verify(exactly = 0) { player.play() }
        }

    @Test
    fun `playback and leaving the app stop any page's song`() =
        runTest(dispatcher) {
            themes.playThemeFor(movieA, pageA)
            advanceUntilIdle()
            clearMocks(player, answers = false)
            themes.stop()
            advanceUntilIdle()
            verify(exactly = 1) { player.stop() }
        }
}
