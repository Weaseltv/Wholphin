package com.github.damontecres.wholphin.ui.detail.movie

import androidx.lifecycle.ViewModelStore
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.ChosenStreams
import com.github.damontecres.wholphin.data.ItemPlaybackRepository
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.TrackChoiceFreshness
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.ItemPlayback
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.ExtrasService
import com.github.damontecres.wholphin.services.FavoriteWatchManager
import com.github.damontecres.wholphin.services.HomeFreshness
import com.github.damontecres.wholphin.services.MediaManagementService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PeopleFavorites
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.ThemeSongPlayer
import com.github.damontecres.wholphin.services.TrailerService
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.successQueryResult
import com.github.damontecres.wholphin.ui.successResponse
import com.github.damontecres.wholphin.util.DataLoadingState
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.api.operations.ItemsApi
import org.jellyfin.sdk.api.operations.LibraryApi
import org.jellyfin.sdk.api.operations.UserLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.jellyfin.sdk.model.api.UserPolicy
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.jellyfin.sdk.model.api.request.GetSimilarItemsRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class MovieNavigationTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val id = UUID.randomUUID()
    private val owner = JellyfinUser(1, UUID.randomUUID(), "test", UUID.randomUUID(), "test", policyState = PolicyState.ADULT)
    private val epoch = MutableStateFlow(1L)
    private val server = mockk<ServerRepository>()
    private val api = mockk<ApiClient>()
    private val itemsApi = mockk<ItemsApi>()
    private val userApi = mockk<UserLibraryApi>()
    private val library = mockk<LibraryApi>()
    private val preferences = mockk<UserPreferencesService>()
    private val prefs = UserPreferences(AppPreferences.getDefaultInstance(), null)
    private val playback = mockk<ItemPlaybackRepository>()
    private val navigation = mockk<NavigationManager>(relaxed = true)
    private val favorites = mockk<FavoriteWatchManager>()
    private val extras = mockk<ExtrasService>()
    private val cast = mockk<PeopleFavorites>()
    private val trailers = mockk<TrailerService>()
    private var movie = BaseItemDto(id = id, type = BaseItemKind.MOVIE)
    private var beforeFetch: suspend () -> Unit = {}
    private var now = 1_000L
    private val memory = MovieDetailsMemory().also { it.nanoTime = { now } }
    private val media = mockk<MediaManagementService>(relaxed = true)
    private val theme = mockk<ThemeSongPlayer>(relaxed = true)
    private val adult =
        mockk<UserPolicy> {
            every { isDisabled } returns false
            every { maxParentalRating } returns null
        }

    @Before
    fun setup() {
        assumeTrue(BuildConfig.FLAVOR == "weaselfin" && PerfFeatures.navigation)
        WholphinDispatchers.configure(dispatcher)
        every { navigation.backStack } returns mutableListOf(Destination.Home(), Destination.MediaItem(id, BaseItemKind.MOVIE))
        every { server.currentUser } returns owner
        every { server.currentUserDto } returns
            mockk<UserDto> {
                every { id } returns owner.id
                every { policy } returns adult
            }
        every { server.sessionEpoch } returns epoch
        every { api.itemsApi } returns itemsApi
        every { api.userLibraryApi } returns userApi
        every { api.libraryApi } returns library
        coEvery { userApi.getItem(id) } coAnswers {
            beforeFetch()
            successResponse(movie)
        }
        coEvery { library.getSimilarItems(any<GetSimilarItemsRequest>()) } returns successQueryResult()
        coEvery { preferences.getCurrent() } returns prefs
        coEvery { playback.loadItemPlayback(id) } returns null
        coEvery { playback.resolveSelectedTracks(any(), any(), prefs) } returns null
        coEvery { playback.getSelectedTracks(id, any(), prefs) } returns null
        coEvery { extras.getExtras(id) } returns emptyList()
        coEvery { cast.getPeopleFor(any()) } returns emptyList()
        every { trailers.getRemoteTrailers(any()) } returns emptyList()
        coEvery { trailers.getLocalTrailers(any()) } returns emptyList()
    }

    @After
    fun cleanup() {
        store.clear()
        WholphinDispatchers.reset()
    }

    private fun open() =
        MovieViewModel(
            api = api,
            seerrService = mockk(),
            context = mockk(),
            navigationManager = navigation,
            serverRepository = server,
            itemPlaybackRepository = playback,
            streamChoiceService = mockk { coEvery { getPlaybackLanguageChoice(any()) } returns null },
            serverReportService = mockk(),
            themeSongPlayer = theme,
            favoriteWatchManager = favorites,
            peopleFavorites = cast,
            trailerService = trailers,
            extrasService = extras,
            userPreferencesService = preferences,
            backdropService = mockk(relaxed = true),
            mediaManagementService = media,
            memory = memory,
            itemId = id,
        ).also {
            // The same key clears the previous page's model, as Back does
            store.put("movie", it)
            it.onResume()
        }

    private fun resumeAt(ticks: Long) =
        movie.copy(
            userData =
                UserItemDataDto(
                    playbackPositionTicks = ticks,
                    playCount = 0,
                    isFavorite = false,
                    played = false,
                    key = "test",
                    itemId = id,
                ),
        )

    /** Open the movie, let every read finish, go Back, and hold the next read until the returned gate opens */
    private fun TestScope.visitThenHoldNextRead(): CompletableDeferred<Unit> {
        open()
        advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        beforeFetch = { gate.await() }
        return gate
    }

    @Test
    fun `preferences overlap the fetch and Play waits for tracks but never waits for extras`() =
        runTest(dispatcher) {
            val itemGate = CompletableDeferred<Unit>()
            val tracksGate = CompletableDeferred<Unit>()
            val extrasGate = CompletableDeferred<Unit>()
            val chosen = mockk<ChosenStreams>()
            beforeFetch = { itemGate.await() }
            coEvery { playback.resolveSelectedTracks(any(), any(), prefs) } coAnswers {
                tracksGate.await()
                chosen
            }
            coEvery { extras.getExtras(id) } coAnswers {
                extrasGate.await()
                emptyList()
            }
            val model = open()
            runCurrent()
            coVerify(exactly = 1) { preferences.getCurrent() }
            coVerify(exactly = 1) { playback.loadItemPlayback(id) }
            itemGate.complete(Unit)
            runCurrent()
            assertNull(model.state.value.movie)
            tracksGate.complete(Unit)
            runCurrent()
            assertEquals(
                id,
                model.state.value.movie
                    ?.id,
            )
            assertSame(chosen, model.state.value.chosenStreams)
            coVerify(exactly = 1) { userApi.getItem(id) }
            coVerify(exactly = 1) { extras.getExtras(id) }
            model.play()
            runCurrent()
            verify(exactly = 1) { navigation.navigateTo(Destination.Playback(id, 0L)) }
            extrasGate.complete(Unit)
            advanceUntilIdle()
        }

    @Test
    fun `resume reads fresh details and tracks while reusing only unchanged optional results`() =
        runTest(dispatcher) {
            val model = open()
            advanceUntilIdle()
            model.onResume()
            advanceUntilIdle()
            coVerify(exactly = 2) { userApi.getItem(id) }
            coVerify(exactly = 2) { playback.loadItemPlayback(id) }
            coVerify(exactly = 2) { playback.resolveSelectedTracks(any(), any(), prefs) }
            coVerify(exactly = 1) { extras.getExtras(id) }
            HomeFreshness.changed()
            model.onResume()
            advanceUntilIdle()
            coVerify(exactly = 2) { extras.getExtras(id) }
        }

    @Test
    fun `a click during resume uses the new position and preserves explicit restart and chapter choices`() =
        runTest(dispatcher) {
            val model = open()
            advanceUntilIdle()
            val wait = CompletableDeferred<Unit>()
            beforeFetch = { wait.await() }
            movie =
                movie.copy(
                    userData =
                        UserItemDataDto(
                            playbackPositionTicks = 810_000_000L,
                            playCount = 0,
                            isFavorite = false,
                            played = false,
                            key = "test",
                            itemId = id,
                        ),
                )
            model.onResume()
            model.play()
            runCurrent()
            verify(exactly = 0) { navigation.navigateTo(any()) }
            wait.complete(Unit)
            advanceUntilIdle()
            verify(exactly = 1) { navigation.navigateTo(Destination.Playback(id, 81_000L)) }
            model.play(0L)
            advanceUntilIdle()
            model.play(42_000L)
            advanceUntilIdle()
            verify(exactly = 1) { navigation.navigateTo(Destination.Playback(id, 0L)) }
            verify(exactly = 1) { navigation.navigateTo(Destination.Playback(id, 42_000L)) }
        }

    @Test
    fun `a waiting Play says so and survives the page loading again`() =
        runTest(dispatcher) {
            val model = open()
            advanceUntilIdle()
            val wait = CompletableDeferred<Unit>()
            beforeFetch = { wait.await() }
            model.onResume()
            model.play(0L)
            runCurrent()
            assertTrue(model.playWaiting.value)
            movie = resumeAt(810_000_000L)
            model.onResume()
            runCurrent()
            assertTrue(model.playWaiting.value)
            verify(exactly = 0) { navigation.navigateTo(any()) }
            wait.complete(Unit)
            advanceUntilIdle()
            // Restart was pressed, so it starts over even though the new read has a resume point
            verify(exactly = 1) { navigation.navigateTo(any()) }
            verify(exactly = 1) { navigation.navigateTo(Destination.Playback(id, 0L)) }
            assertFalse(model.playWaiting.value)

            val again = CompletableDeferred<Unit>()
            beforeFetch = { again.await() }
            model.onResume()
            model.play()
            runCurrent()
            assertTrue(model.playWaiting.value)
            model.cancelPlay()
            model.onResume()
            runCurrent()
            assertFalse(model.playWaiting.value)
            again.complete(Unit)
            advanceUntilIdle()
            verify(exactly = 1) { navigation.navigateTo(any()) }
        }

    @Test
    fun `Play waits for a version save and Back cancels a waiting click`() =
        runTest(dispatcher) {
            val model = open()
            advanceUntilIdle()
            val version = UUID.randomUUID()
            val wait = CompletableDeferred<Unit>()
            val saved = ItemPlayback(userId = owner.rowId, itemId = id, sourceId = version)
            val chosen = mockk<ChosenStreams>()
            coEvery { playback.savePlayVersion(id, version) } coAnswers {
                wait.await()
                saved
            }
            every { playback.getChosenItemFromPlayback(any(), saved, null, prefs) } returns chosen
            model.savePlayVersion(checkNotNull(model.state.value.movie), version)
            model.play()
            runCurrent()
            verify(exactly = 0) { navigation.navigateTo(any()) }
            model.cancelPlay()
            wait.complete(Unit)
            advanceUntilIdle()
            assertSame(chosen, model.state.value.chosenStreams)
            verify(exactly = 0) { navigation.navigateTo(any()) }
            model.play()
            advanceUntilIdle()
            verify(exactly = 1) { navigation.navigateTo(Destination.Playback(id, 0L)) }
        }

    @Test
    fun `a matching watch response updates progress without a second detail fetch`() =
        runTest(dispatcher) {
            val model = open()
            advanceUntilIdle()
            coEvery { favorites.setWatched(id, true) } returns
                UserItemDataDto(
                    playbackPositionTicks = 0L,
                    playCount = 1,
                    isFavorite = false,
                    played = true,
                    key = "test",
                    itemId = id,
                )
            model.setWatched(id, true)
            advanceUntilIdle()
            assertTrue(
                model.state.value.movie
                    ?.played == true,
            )
            coVerify(exactly = 1) { userApi.getItem(id) }
        }

    @Test
    fun `a changed session while tracks load discards details and Play`() =
        runTest(dispatcher) {
            val wait = CompletableDeferred<Unit>()
            coEvery { playback.resolveSelectedTracks(any(), any(), prefs) } coAnswers {
                wait.await()
                null
            }
            val model = open()
            runCurrent()
            epoch.value++
            wait.complete(Unit)
            model.play()
            advanceUntilIdle()
            assertNull(model.state.value.movie)
            coVerify(exactly = 0) { extras.getExtras(id) }
            verify(exactly = 0) { navigation.navigateTo(any()) }
        }

    @Test
    fun `a destroyed page stops only the theme song it asked for`() =
        runTest(dispatcher) {
            val model = open()
            advanceUntilIdle()
            model.maybePlayThemeSong(id)
            advanceUntilIdle()
            model.onKeptOnPop()
            store.clear()
            verify(exactly = 1) { theme.playThemeFor(id, model) }
            verify(atLeast = 1) { theme.stop(model) }
            verify(exactly = 0) { theme.stop(null) }
        }

    @Test
    fun `an unexpected item id is never playable`() =
        runTest(dispatcher) {
            movie = movie.copy(id = UUID.randomUUID())
            val model = open()
            advanceUntilIdle()
            assertTrue(model.state.value.loading is DataLoadingState.Error)
            model.play()
            advanceUntilIdle()
            coVerify(exactly = 0) { playback.resolveSelectedTracks(any(), any(), any()) }
            verify(exactly = 0) { navigation.navigateTo(any()) }
        }

    @Test
    fun `restricted pages skip hidden sections and refresh permitted recommendations`() =
        runTest(dispatcher) {
            assumeTrue(BuildConfig.KID_PROFILES_ENABLED)
            every { server.currentUser } returns owner.copy(policyState = PolicyState.KID)
            coEvery { library.getSimilarItems(any<GetSimilarItemsRequest>()) } returns successQueryResult(listOf(movie))
            val model = open()
            advanceUntilIdle()
            assertEquals(
                id,
                model.state.value.similar
                    .single()
                    .id,
            )
            model.onResume()
            assertTrue(model.state.value.loading is DataLoadingState.Success)
            assertEquals(
                id,
                model.state.value.similar
                    .single()
                    .id,
            )
            advanceUntilIdle()
            coVerify(exactly = 2) { library.getSimilarItems(any<GetSimilarItemsRequest>()) }
            coVerify(exactly = 0) { extras.getExtras(id) }
            coVerify(exactly = 0) { cast.getPeopleFor(any()) }
            coVerify(exactly = 0) { trailers.getLocalTrailers(any()) }
        }

    @Test
    fun `re-entry shows the remembered page with tracks read again and Play waits for the new resume point`() =
        runTest(dispatcher) {
            val gate = visitThenHoldNextRead()
            val shown = checkNotNull(memory.get(MovieDetailsMemory.Key.of(owner, epoch.value, id, adult), HomeFreshness.mark())).movie
            val chosen = mockk<ChosenStreams>()
            coEvery { playback.resolveSelectedTracks(any(), any(), prefs) } returns chosen
            movie = resumeAt(810_000_000L)
            val model = open()
            runCurrent()
            val remembered = model.state.value
            assertSame(shown, remembered.movie)
            assertFalse(remembered.verified)
            assertSame(chosen, remembered.chosenStreams)
            assertTrue("rows wait for the read", remembered.similar.isEmpty() && remembered.trailers.isEmpty())
            // The first visit's read, then the remembered page's own lookup
            coVerify(exactly = 2) { playback.resolveSelectedTracks(shown, null, prefs) }
            model.play()
            runCurrent()
            verify(exactly = 0) { navigation.navigateTo(any()) }
            gate.complete(Unit)
            advanceUntilIdle()
            assertTrue(model.state.value.verified)
            assertEquals(
                810_000_000L,
                model.state.value.movie
                    ?.data
                    ?.userData
                    ?.playbackPositionTicks,
            )
            verify(exactly = 1) { navigation.navigateTo(Destination.Playback(id, 81_000L)) }
            // Another resume point is another item: its rows are loaded again
            coVerify(exactly = 2) { extras.getExtras(id) }
        }

    @Test
    fun `an unchanged movie keeps its remembered views and rows without asking for the rows again`() =
        runTest(dispatcher) {
            val similar = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.MOVIE)
            coEvery { library.getSimilarItems(any<GetSimilarItemsRequest>()) } returns successQueryResult(listOf(similar))
            val gate = visitThenHoldNextRead()
            val model = open()
            runCurrent()
            val remembered = checkNotNull(model.state.value.movie)
            assertTrue(
                model.state.value.similar
                    .isEmpty(),
            )
            gate.complete(Unit)
            advanceUntilIdle()
            val state = model.state.value
            assertTrue(state.verified)
            assertSame(remembered, state.movie)
            assertEquals(similar.id, state.similar.single().id)
            coVerify(exactly = 2) { userApi.getItem(id) }
            coVerify(exactly = 1) { library.getSimilarItems(any<GetSimilarItemsRequest>()) }
            coVerify(exactly = 1) { extras.getExtras(id) }
            coVerify(exactly = 1) { cast.getPeopleFor(any()) }
            coVerify(exactly = 1) { trailers.getLocalTrailers(any()) }
        }

    @Test
    fun `a failed read replaces the remembered page, drops waiting actions and is not remembered`() =
        runTest(dispatcher) {
            val gate = visitThenHoldNextRead()
            movie = movie.copy(id = UUID.randomUUID())
            val model = open()
            runCurrent()
            assertNotNull(model.state.value.movie)
            var opened = false
            model.whenVerified { opened = true }
            model.play()
            gate.complete(Unit)
            advanceUntilIdle()
            assertTrue(model.state.value.loading is DataLoadingState.Error)
            assertFalse(opened)
            verify(exactly = 0) { navigation.navigateTo(any()) }
            val again = CompletableDeferred<Unit>()
            beforeFetch = { again.await() }
            val next = open()
            runCurrent()
            assertTrue(next.state.value.loading is DataLoadingState.Pending)
            again.complete(Unit)
            advanceUntilIdle()
        }

    @Test
    fun `a change since the last read, its age or another session shows nothing until the read`() =
        runTest(dispatcher) {
            fun opensEmpty() {
                val gate = CompletableDeferred<Unit>()
                beforeFetch = { gate.await() }
                val model = open()
                dispatcher.scheduler.runCurrent()
                assertNull(model.state.value.movie)
                gate.complete(Unit)
                dispatcher.scheduler.advanceUntilIdle()
                assertTrue(model.state.value.verified)
                beforeFetch = {}
            }
            open()
            advanceUntilIdle()
            HomeFreshness.changed()
            opensEmpty()
            now += MovieDetailsMemory.REUSE_NANOS
            opensEmpty()
            epoch.value++
            opensEmpty()
            every { server.currentUser } returns owner.copy(maxParentalRating = 12)
            opensEmpty()
        }

    @Test
    fun `kid and unknown profiles never see a remembered page`() =
        runTest(dispatcher) {
            assumeTrue(BuildConfig.KID_PROFILES_ENABLED)
            listOf(PolicyState.KID, PolicyState.UNKNOWN).forEach { policy ->
                every { server.currentUser } returns owner.copy(policyState = policy)
                beforeFetch = {}
                val gate = visitThenHoldNextRead()
                val model = open()
                runCurrent()
                assertTrue(model.state.value.loading is DataLoadingState.Pending)
                gate.complete(Unit)
                advanceUntilIdle()
                assertTrue(model.state.value.verified)
            }
        }

    @Test
    fun `More waits for the read and leaving the page drops it`() =
        runTest(dispatcher) {
            val gate = visitThenHoldNextRead()
            val model = open()
            runCurrent()
            var opened: BaseItem? = null
            model.whenVerified { opened = it }
            runCurrent()
            assertNull(opened)
            gate.complete(Unit)
            advanceUntilIdle()
            assertSame(model.state.value.movie, opened)

            opened = null
            val next = CompletableDeferred<Unit>()
            beforeFetch = { next.await() }
            val again = open()
            runCurrent()
            again.whenVerified { opened = it }
            again.cancelPlay()
            next.complete(Unit)
            advanceUntilIdle()
            assertNull(opened)
        }

    @Test
    fun `a stale movie button cannot reverse a change already made on another device`() =
        runTest(dispatcher) {
            movie = resumeAt(0L)
            val gate = visitThenHoldNextRead()
            val updated = movie.userData!!.copy(played = true, playCount = 1, isFavorite = true)
            movie = movie.copy(userData = updated)
            val model = open()
            runCurrent()
            assertFalse(checkNotNull(model.state.value.movie).played)
            model.setWatched(id, true)
            model.setFavorite(id, true)
            runCurrent()
            coVerify(exactly = 0) { favorites.setWatched(any(), any()) }
            coVerify(exactly = 0) { favorites.setFavorite(any(), any()) }
            gate.complete(Unit)
            advanceUntilIdle()
            coVerify(exactly = 0) { favorites.setWatched(any(), any()) }
            coVerify(exactly = 0) { favorites.setFavorite(any(), any()) }
            assertTrue(checkNotNull(model.state.value.movie).favorite)
            assertTrue(checkNotNull(model.state.value.movie).played)
        }

    @Test
    fun `a second press before the button changes writes once and the next deliberate press can undo it`() =
        runTest(dispatcher) {
            movie = resumeAt(0L)
            val model = open()
            advanceUntilIdle()
            val first = CompletableDeferred<Unit>()
            val original = checkNotNull(movie.userData)
            val watched = original.copy(played = true, playCount = 1)
            coEvery { favorites.setWatched(id, true) } coAnswers {
                first.await()
                watched
            }
            coEvery { favorites.setFavorite(id, true) } returns watched.copy(isFavorite = true)
            coEvery { favorites.setWatched(id, false) } returns original.copy(isFavorite = true)
            model.setWatched(id, true)
            model.setWatched(id, true)
            runCurrent()
            assertFalse(checkNotNull(model.state.value.movie).played)
            first.complete(Unit)
            advanceUntilIdle()
            assertTrue(checkNotNull(model.state.value.movie).played)
            model.setFavorite(id, true)
            model.setFavorite(id, true)
            advanceUntilIdle()
            assertTrue(checkNotNull(model.state.value.movie).favorite)
            model.setWatched(id, false)
            advanceUntilIdle()
            assertFalse(checkNotNull(model.state.value.movie).played)
            assertTrue(checkNotNull(model.state.value.movie).favorite)
            coVerify(exactly = 1) { favorites.setWatched(id, true) }
            coVerify(exactly = 1) { favorites.setFavorite(id, true) }
            coVerify(exactly = 1) { favorites.setWatched(id, false) }
        }

    @Test
    fun `More on an already confirmed page opens once while resume is refreshing it`() =
        runTest(dispatcher) {
            val model = open()
            advanceUntilIdle()
            val gate = CompletableDeferred<Unit>()
            beforeFetch = { gate.await() }
            model.onResume()
            runCurrent()
            val opened = mutableListOf<UUID>()
            model.whenVerified { opened += it.id }
            assertEquals(listOf(id), opened)
            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf(id), opened)
        }

    @Test
    fun `a stack pop drops waiting Play and More before the fragment has paused`() =
        runTest(dispatcher) {
            val gate = visitThenHoldNextRead()
            val model = open()
            runCurrent()
            var opened = false
            model.whenVerified { opened = true }
            model.play()
            runCurrent()
            navigation.backStack.removeAt(1)
            gate.complete(Unit)
            advanceUntilIdle()
            assertFalse(opened)
            verify(exactly = 0) { navigation.navigateTo(any()) }
        }

    @Test
    fun `an unverified profile never receives a remembered movie`() =
        runTest(dispatcher) {
            val gate = visitThenHoldNextRead()
            every { server.currentUserDto } returns null
            val model = open()
            runCurrent()
            assertNull(model.state.value.movie)
            gate.complete(Unit)
            advanceUntilIdle()
            assertTrue(model.state.value.verified)
        }

    @Test
    fun `an edit on a remembered page waits for the read and Delete is offered only after it`() =
        runTest(dispatcher) {
            val offered = mutableListOf<BaseItem?>()
            coEvery { media.collectCanDelete(any(), any()) } coAnswers { firstArg<Flow<BaseItem?>>().collect { offered += it } }
            coEvery { favorites.setWatched(id, true) } returns resumeAt(0L).userData!!.copy(played = true, playCount = 1)
            val gate = visitThenHoldNextRead()
            offered.clear()
            val model = open()
            runCurrent()
            assertNotNull(model.state.value.movie)
            model.setWatched(id, true)
            runCurrent()
            coVerify(exactly = 0) { favorites.setWatched(any(), any()) }
            assertTrue(offered.isNotEmpty() && offered.all { it == null })
            gate.complete(Unit)
            advanceUntilIdle()
            coVerify(exactly = 1) { favorites.setWatched(id, true) }
            assertTrue(
                model.state.value.movie
                    ?.played == true,
            )
            assertEquals(id, offered.last()?.id)
        }

    @Test
    fun `first open with adult openingCard previews synchronously while Play and Delete wait for live verification`() =
        runTest(dispatcher) {
            val offered = mutableListOf<BaseItem?>()
            coEvery { media.collectCanDelete(any(), any()) } coAnswers { firstArg<Flow<BaseItem?>>().collect { offered += it } }
            val card = BaseItem(movie.copy(name = "Preview Movie"))
            val dest = Destination.MediaItem(card).stampOpening(epoch.value, owner.id)
            every { navigation.backStack } returns mutableListOf(Destination.Home(), dest)
            val gate = CompletableDeferred<Unit>()
            beforeFetch = { gate.await() }
            movie = resumeAt(600_000_000L).copy(name = "Preview Movie")

            val model = open()
            // Synchronous preview before any coroutine dispatcher ticks
            assertSame(card, model.state.value.movie)
            assertFalse(model.state.value.verified)
            assertNull(model.state.value.chosenStreams)
            runCurrent()
            assertTrue(offered.isNotEmpty() && offered.all { it == null })
            model.play()
            runCurrent()
            verify(exactly = 0) { navigation.navigateTo(any()) }

            gate.complete(Unit)
            advanceUntilIdle()
            assertTrue(model.state.value.verified)
            assertEquals(
                600_000_000L,
                model.state.value.movie
                    ?.data
                    ?.userData
                    ?.playbackPositionTicks,
            )
            assertEquals(id, offered.last()?.id)
            verify(exactly = 1) { navigation.navigateTo(Destination.Playback(id, 60_000L)) }
        }

    @Test
    fun `kid, unknown, or mismatched openingCard is never previewed`() =
        runTest(dispatcher) {
            assumeTrue(BuildConfig.KID_PROFILES_ENABLED)
            val card = BaseItem(movie.copy(name = "Adult Movie"))
            val gate = CompletableDeferred<Unit>()
            beforeFetch = { gate.await() }

            // Kid & unknown profiles never read openingCard
            listOf(PolicyState.KID, PolicyState.UNKNOWN).forEach { policy ->
                every { server.currentUser } returns owner.copy(policyState = policy)
                val dest = Destination.MediaItem(card).stampOpening(epoch.value, owner.id)
                every { navigation.backStack } returns mutableListOf(Destination.Home(), dest)
                val model = open()
                assertNull(model.state.value.movie)
                assertTrue(model.state.value.loading is DataLoadingState.Pending)
            }

            // Adult with mismatched epoch or userId never reads openingCard
            every { server.currentUser } returns owner
            listOf(
                Destination.MediaItem(card).stampOpening(epoch.value + 1, owner.id),
                Destination.MediaItem(card).stampOpening(epoch.value, UUID.randomUUID()),
            ).forEach { dest ->
                every { navigation.backStack } returns mutableListOf(Destination.Home(), dest)
                val model = open()
                assertNull(model.state.value.movie)
            }
            gate.complete(Unit)
            advanceUntilIdle()
        }

    @Test
    fun `lean return verification merges live userData and canDelete on ETag match without full getItem`() =
        runTest(dispatcher) {
            movie = movie.copy(etag = "etag-v1", canDelete = false, specialFeatureCount = 0)
            open()
            advanceUntilIdle()
            coVerify(exactly = 1) { userApi.getItem(id) }
            coVerify(exactly = 0) { extras.getExtras(id) }

            val liveUserData =
                UserItemDataDto(
                    playbackPositionTicks = 420_000_000L,
                    playCount = 1,
                    isFavorite = true,
                    played = false,
                    key = "test",
                    itemId = id,
                )
            coEvery { itemsApi.getItems(any<GetItemsRequest>()) } returns
                successQueryResult(
                    listOf(
                        BaseItemDto(
                            id = id,
                            type = BaseItemKind.MOVIE,
                            etag = "etag-v1",
                            canDelete = true,
                            userData = liveUserData,
                        ),
                    ),
                )

            val model = open()
            advanceUntilIdle()
            assertTrue(model.state.value.verified)
            assertEquals(
                420_000_000L,
                model.state.value.movie
                    ?.data
                    ?.userData
                    ?.playbackPositionTicks,
            )
            assertEquals(
                true,
                model.state.value.movie
                    ?.data
                    ?.canDelete,
            )
            assertTrue(
                model.state.value.movie
                    ?.favorite == true,
            )
            // Lean check satisfied without a second full getItem
            coVerify(exactly = 1) { userApi.getItem(id) }
            coVerify(exactly = 1) { itemsApi.getItems(any<GetItemsRequest>()) }
        }

    @Test
    fun `lean return verification falls back to full getItem on ETag mismatch`() =
        runTest(dispatcher) {
            movie = movie.copy(etag = "etag-v1", name = "Old Name")
            open()
            advanceUntilIdle()

            movie = movie.copy(etag = "etag-v2", name = "Updated Name")
            coEvery { itemsApi.getItems(any<GetItemsRequest>()) } returns
                successQueryResult(
                    listOf(
                        BaseItemDto(id = id, type = BaseItemKind.MOVIE, etag = "etag-v2"),
                    ),
                )

            val model = open()
            advanceUntilIdle()
            assertTrue(model.state.value.verified)
            assertEquals(
                "Updated Name",
                model.state.value.movie
                    ?.name,
            )
            coVerify(exactly = 2) { userApi.getItem(id) }
        }

    @Test
    fun `lean return verification fails closed when item is removed or access revoked`() =
        runTest(dispatcher) {
            movie = movie.copy(etag = "etag-v1")
            open()
            advanceUntilIdle()

            val gate = CompletableDeferred<Unit>()
            coEvery { itemsApi.getItems(any<GetItemsRequest>()) } coAnswers {
                gate.await()
                successQueryResult(emptyList())
            }

            val model = open()
            assertNotNull(model.state.value.movie)
            assertFalse(model.state.value.verified)
            model.play()
            gate.complete(Unit)
            advanceUntilIdle()

            assertTrue(model.state.value.loading is DataLoadingState.Error)
            verify(exactly = 0) { navigation.navigateTo(any()) }
            assertNull(memory.get(MovieDetailsMemory.Key.of(owner, epoch.value, id, adult), HomeFreshness.mark()))
        }

    @Test
    fun `re-entry serves cached chosenStreams synchronously and invalidates them when TrackChoiceFreshness moves`() =
        runTest(dispatcher) {
            val firstChosen = mockk<ChosenStreams>()
            coEvery { playback.resolveSelectedTracks(any(), any(), prefs) } returns firstChosen
            val gate = visitThenHoldNextRead()

            val model = open()
            // Synchronous hit before dispatcher ticks
            assertSame(firstChosen, model.state.value.chosenStreams)
            assertFalse(model.state.value.verified)
            gate.complete(Unit)
            advanceUntilIdle()

            // Bumping TrackChoiceFreshness clears cached chosenStreams synchronously on next open
            TrackChoiceFreshness.changed()
            val secondGate = CompletableDeferred<Unit>()
            beforeFetch = { secondGate.await() }
            val next = open()
            assertNull(next.state.value.chosenStreams)
            secondGate.complete(Unit)
            advanceUntilIdle()
            assertSame(firstChosen, next.state.value.chosenStreams)
        }

    @Test
    fun `lean return with matching ETag and fresh cached chosenStreams reuses tracks without Room reload`() =
        runTest(dispatcher) {
            movie = movie.copy(etag = "etag-v1")
            val firstChosen = mockk<ChosenStreams>()
            coEvery { playback.resolveSelectedTracks(any(), any(), prefs) } returns firstChosen
            open()
            advanceUntilIdle()
            coVerify(exactly = 1) { playback.loadItemPlayback(id) }
            coVerify(exactly = 1) { playback.resolveSelectedTracks(any(), any(), prefs) }

            coEvery { itemsApi.getItems(any<GetItemsRequest>()) } returns
                successQueryResult(
                    listOf(
                        BaseItemDto(id = id, type = BaseItemKind.MOVIE, etag = "etag-v1"),
                    ),
                )

            val returned = open()
            advanceUntilIdle()
            assertTrue(returned.state.value.verified)
            assertSame(firstChosen, returned.state.value.chosenStreams)
            coVerify(exactly = 1) { userApi.getItem(id) }
            coVerify(exactly = 1) { itemsApi.getItems(any<GetItemsRequest>()) }
            coVerify(exactly = 1) { playback.loadItemPlayback(id) }
            coVerify(exactly = 1) { playback.resolveSelectedTracks(any(), any(), prefs) }

            // Moving TrackChoiceFreshness forces a fresh track reload on the next lean return.
            TrackChoiceFreshness.changed()
            val refreshed = open()
            advanceUntilIdle()
            assertTrue(refreshed.state.value.verified)
            assertSame(firstChosen, refreshed.state.value.chosenStreams)
            coVerify(exactly = 2) { playback.loadItemPlayback(id) }
            coVerify(exactly = 2) { playback.resolveSelectedTracks(any(), any(), prefs) }
        }
}
