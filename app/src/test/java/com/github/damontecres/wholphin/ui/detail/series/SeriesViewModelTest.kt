package com.github.damontecres.wholphin.ui.detail.series

import androidx.lifecycle.ViewModelStore
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.ChosenStreams
import com.github.damontecres.wholphin.data.ItemPlaybackRepository
import com.github.damontecres.wholphin.data.PlaybackLanguageChoiceDao
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.TrackChoiceFreshness
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PlaybackLanguageChoice
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.ActivePlaybackRegistry
import com.github.damontecres.wholphin.services.DeletedItem
import com.github.damontecres.wholphin.services.ExtrasService
import com.github.damontecres.wholphin.services.FavoriteWatchManager
import com.github.damontecres.wholphin.services.HomeFreshness
import com.github.damontecres.wholphin.services.MediaManagementService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PeopleFavorites
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.StreamChoiceService
import com.github.damontecres.wholphin.services.TrailerService
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.ui.detail.movie.SeriesDetailsMemory
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.successQueryResult
import com.github.damontecres.wholphin.ui.successResponse
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.tvShowsApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.api.operations.ItemsApi
import org.jellyfin.sdk.api.operations.LibraryApi
import org.jellyfin.sdk.api.operations.TvShowsApi
import org.jellyfin.sdk.api.operations.UserLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.jellyfin.sdk.model.api.UserPolicy
import org.jellyfin.sdk.model.api.request.GetEpisodesRequest
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.jellyfin.sdk.model.api.request.GetSimilarItemsRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

/** The series and season pages after the speed work: long seasons, and what is shown on coming back to them */
@OptIn(ExperimentalCoroutinesApi::class)
class SeriesViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val seriesId = UUID.randomUUID()
    private val seasonId = UUID.randomUUID()
    private val owner = JellyfinUser(1, UUID.randomUUID(), "test", UUID.randomUUID(), "test", policyState = PolicyState.ADULT)
    private val server = mockk<ServerRepository>()
    private val api = mockk<ApiClient>()
    private val itemsApi = mockk<ItemsApi>()
    private val showsApi = mockk<TvShowsApi>()
    private val userApi = mockk<UserLibraryApi>()
    private val library = mockk<LibraryApi>()
    private val navigation = mockk<NavigationManager>(relaxed = true)
    private val preferences = mockk<UserPreferencesService>()
    private val prefs = UserPreferences(AppPreferences.getDefaultInstance(), null)
    private val playback = mockk<ItemPlaybackRepository>()
    private val languages = mockk<PlaybackLanguageChoiceDao>()
    private val streams = mockk<StreamChoiceService>()
    private val favorites = mockk<FavoriteWatchManager>()
    private val extras = mockk<ExtrasService>()
    private val cast = mockk<PeopleFavorites>()
    private val trailers = mockk<TrailerService>()
    private val media = mockk<MediaManagementService>(relaxed = true)
    private val adult =
        mockk<UserPolicy> {
            every { isDisabled } returns false
            every { maxParentalRating } returns null
        }

    private var clock = 1_000_000L
    private var seasons = listOf(BaseItemDto(id = seasonId, type = BaseItemKind.SEASON, indexNumber = 1))
    private var episodes = emptyList<BaseItemDto>()
    private var seasonReads = 0
    private val episodeReads = mutableListOf<GetEpisodesRequest>()

    @Before
    fun setup() {
        assumeTrue(BuildConfig.FLAVOR == "weaselfin" && PerfFeatures.navigation)
        WholphinDispatchers.configure(dispatcher)
        every { server.currentUser } returns owner
        every { server.currentUserDto } returns
            mockk<UserDto> {
                every { id } returns owner.id
                every { policy } returns adult
            }
        every { server.sessionEpoch } returns MutableStateFlow(1L)
        every { api.itemsApi } returns itemsApi
        every { api.tvShowsApi } returns showsApi
        every { api.userLibraryApi } returns userApi
        every { api.libraryApi } returns library
        coEvery { userApi.getItem(seriesId) } returns successResponse(BaseItemDto(id = seriesId, type = BaseItemKind.SERIES))
        coEvery { itemsApi.getItems(any<GetItemsRequest>()) } coAnswers {
            seasonReads++
            successQueryResult(seasons)
        }
        coEvery { showsApi.getEpisodes(any<GetEpisodesRequest>()) } coAnswers {
            val request = firstArg<GetEpisodesRequest>()
            episodeReads += request
            val page = episodes.drop(request.startIndex ?: 0).take(request.limit ?: episodes.size)
            successQueryResult(page, episodes.size)
        }
        coEvery { library.getSimilarItems(any<GetSimilarItemsRequest>()) } returns successQueryResult()
        coEvery { preferences.getCurrent() } returns prefs
        coEvery { playback.loadItemPlayback(any()) } returns null
        coEvery { languages.get(owner.rowId, seriesId) } returns null
        coEvery { extras.getExtras(any()) } returns emptyList()
        coEvery { cast.getPeopleFor(any()) } returns emptyList()
        every { trailers.getRemoteTrailers(any()) } returns emptyList()
        coEvery { trailers.getLocalTrailers(any()) } returns emptyList()
        every { media.deletedItemFlow } returns MutableSharedFlow<DeletedItem>()
    }

    @After
    fun cleanup() {
        store.clear()
        WholphinDispatchers.reset()
    }

    private fun open(
        type: SeriesPageType,
        ids: SeasonEpisodeIds? = null,
    ): SeriesViewModel {
        val page =
            if (type == SeriesPageType.OVERVIEW) {
                Destination.SeriesOverview(seriesId, BaseItemKind.SERIES, ids)
            } else {
                Destination.MediaItem(seriesId, BaseItemKind.SERIES)
            }
        every { navigation.backStack } returns mutableListOf(Destination.Home(), page)
        return SeriesViewModel(
            api = api,
            context = mockk(),
            serverRepository = server,
            navigationManager = navigation,
            itemPlaybackRepository = playback,
            playbackLanguageChoiceDao = languages,
            seriesMemory = SeriesDetailsMemory(),
            themeSongPlayer = mockk(relaxed = true),
            favoriteWatchManager = favorites,
            peopleFavorites = cast,
            trailerService = trailers,
            extrasService = extras,
            streamChoiceService = streams,
            serverReportService = mockk(),
            userPreferencesService = preferences,
            backdropService = mockk(relaxed = true),
            seerrService = mockk(),
            mediaManagementService = media,
            activePlaybackRegistry = ActivePlaybackRegistry(),
            seriesId = seriesId,
            seasonEpisodeIds = ids,
            seriesPageType = type,
        ).also {
            it.now = { clock }
            store.put("series", it)
        }
    }

    private fun openSeason(
        episodeId: UUID? = null,
        episodeNumber: Int? = null,
    ) = open(SeriesPageType.OVERVIEW, SeasonEpisodeIds(seasonId, 1, episodeId, episodeNumber))

    private fun season(
        size: Int,
        firstNumber: Int = 1,
    ) = List(size) {
        BaseItemDto(
            id = UUID.randomUUID(),
            type = BaseItemKind.EPISODE,
            indexNumber = firstNumber + it,
            parentIndexNumber = 1,
            parentId = seasonId,
            seriesId = seriesId,
        )
    }

    private fun BaseItemDto.watched() = copy(userData = userData(id))

    private fun userData(itemId: UUID) =
        UserItemDataDto(
            playbackPositionTicks = 0L,
            playCount = 1,
            isFavorite = false,
            played = true,
            key = "test",
            itemId = itemId,
        )

    private fun SeriesViewModel.shown() = state.value.episodes as EpisodeList.Success

    @Test
    fun `an episode deep in a long season is found without reading the season page by page`() =
        runTest(dispatcher) {
            // Numbers that run on through the series, so the number says nothing about the position
            episodes = season(600, firstNumber = 1001)
            val target = episodes[437]
            val model = openSeason(target.id, target.indexNumber)
            advanceUntilIdle()
            val shown = model.shown()
            assertEquals(437, shown.initialEpisodeIndex)
            assertEquals(437, model.position.value.episodeRowIndex)
            assertEquals(target.id, shown.episodes[437]?.id)
            // The page its number pointed at, the ids and numbers of the whole season, and the page it is on
            assertEquals(3, episodeReads.size)
            val lookup = episodeReads.single { it.limit == null }
            assertFalse(ItemFields.MEDIA_SOURCES in lookup.fields.orEmpty())
        }

    @Test
    fun `an episode on the first page read needs no other request`() =
        runTest(dispatcher) {
            episodes = season(100)
            val model = openSeason(episodes[60].id, 61)
            advanceUntilIdle()
            assertEquals(60, model.shown().initialEpisodeIndex)
            assertEquals(listOf(50), episodeReads.map { it.startIndex })
        }

    @Test
    fun `episodes are read ahead of the focused one and stay loaded behind it`() =
        runTest(dispatcher) {
            episodes = season(300)
            val model = openSeason()
            advanceUntilIdle()
            assertEquals(listOf(0), episodeReads.map { it.startIndex })
            model.readAhead(2)
            advanceUntilIdle()
            assertEquals(1, episodeReads.size)
            model.readAhead(10)
            advanceUntilIdle()
            assertEquals(listOf(0, 25), episodeReads.map { it.startIndex })
            for (index in 0 until 300) {
                model.readAhead(index)
                advanceUntilIdle()
                assertTrue(model.shown().episodes[index] != null)
            }
            for (index in 299 downTo 0) model.readAhead(index)
            advanceUntilIdle()
            assertEquals(12, episodeReads.size)
        }

    @Test
    fun `coming back to a season reads its loaded episodes again only after a change or a while`() =
        runTest(dispatcher) {
            episodes = season(60)
            val model = openSeason()
            advanceUntilIdle()
            model.readAhead(10)
            advanceUntilIdle()
            val list = model.shown().episodes
            episodeReads.clear()

            model.onLeavePage()
            model.onBackFromPage(0)
            advanceUntilIdle()
            assertEquals(0, episodeReads.size)

            // Watched on another device: nothing changed here, but a while has passed
            episodes = episodes.map { it.watched() }
            clock += 30_000L
            model.onBackFromPage(0)
            advanceUntilIdle()
            assertEquals(listOf(0, 25), episodeReads.mapNotNull { it.startIndex }.sorted())
            assertSame(list, model.shown().episodes)
            assertTrue(list[0]?.played == true)
            assertTrue(list[30]?.played == true)

            episodeReads.clear()
            HomeFreshness.changed()
            model.onBackFromPage(0)
            advanceUntilIdle()
            assertEquals(2, episodeReads.size)
        }

    @Test
    fun `episodes that did not load are asked for again on the page's episode`() =
        runTest(dispatcher) {
            episodes = season(20)
            var offline = true
            coEvery { showsApi.getEpisodes(any<GetEpisodesRequest>()) } coAnswers {
                if (offline) throw IllegalStateException("offline")
                val request = firstArg<GetEpisodesRequest>()
                successQueryResult(episodes.drop(request.startIndex ?: 0).take(request.limit ?: episodes.size), episodes.size)
            }
            val model = openSeason(episodes[7].id, 8)
            advanceUntilIdle()
            assertTrue(model.state.value.episodes is EpisodeList.Error)
            assertTrue(model.state.value.verified)

            model.retryEpisodes()
            assertTrue(model.state.value.episodes is EpisodeList.Loading)
            advanceUntilIdle()
            assertTrue(model.state.value.episodes is EpisodeList.Error)

            offline = false
            model.retryEpisodes()
            advanceUntilIdle()
            assertEquals(7, model.shown().initialEpisodeIndex)
            assertEquals(SeriesOverviewPosition(0, 7), model.position.value)
            val shown = model.shown()
            model.retryEpisodes()
            advanceUntilIdle()
            assertSame(shown, model.shown())
        }

    @Test
    fun `season badges follow a change here and one made on another device`() =
        runTest(dispatcher) {
            val model = open(SeriesPageType.DETAILS)
            advanceUntilIdle()
            model.refresh()
            model.refresh()
            advanceUntilIdle()
            assertEquals(1, seasonReads)
            val list = model.state.value.seasons

            coEvery { favorites.setWatched(seasonId, true) } returns userData(seasonId)
            seasons = seasons.map { it.watched() }
            model.setWatched(seasonId, true, null)
            advanceUntilIdle()
            assertEquals(2, seasonReads)
            assertSame(list, model.state.value.seasons)
            assertTrue(list[0]?.played == true)

            seasons = seasons.map { it.copy(userData = null) }
            clock += 30_000L
            model.refresh()
            advanceUntilIdle()
            assertEquals(3, seasonReads)
            assertFalse(list[0]?.played == true)
        }

    @Test
    fun `a track choice saved in the player shows on return`() =
        runTest(dispatcher) {
            val before = mockk<ChosenStreams>()
            val after = mockk<ChosenStreams>()
            val saved = PlaybackLanguageChoice(owner.rowId, seriesId, audioLanguage = "jpn")
            every { playback.getChosenItemFromPlayback(any(), null, null, prefs) } returns before
            every { playback.getChosenItemFromPlayback(any(), null, saved, prefs) } returns after
            coEvery { streams.getPlaybackLanguageChoice(any()) } returns null
            episodes = season(3)
            val model = openSeason()
            advanceUntilIdle()
            val episode = BaseItem(episodes[0])
            model.lookUpChosenTracks(episode.id, episode)
            advanceUntilIdle()
            assertSame(before, model.state.value.chosenStreams)

            coEvery { streams.getPlaybackLanguageChoice(any()) } returns saved
            TrackChoiceFreshness.changed()
            model.lookUpChosenTracks(episode.id, episode)
            advanceUntilIdle()
            assertSame(after, model.state.value.chosenStreams)
        }
}
