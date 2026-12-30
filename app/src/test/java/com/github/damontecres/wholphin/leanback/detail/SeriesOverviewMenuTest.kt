package com.github.damontecres.wholphin.leanback.detail

import android.app.Activity
import android.app.Application
import androidx.core.view.descendants
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.AppDatabase
import com.github.damontecres.wholphin.data.CurrentUser
import com.github.damontecres.wholphin.data.ItemPlaybackRepository
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.ItemPlayback
import com.github.damontecres.wholphin.data.model.JellyfinServer
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.leanback.widget.control.AppListItem
import com.github.damontecres.wholphin.leanback.widget.dialog.MenuDialog
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.ActivePlaybackRegistry
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.StreamChoiceService
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.test.TrackExamples
import com.github.damontecres.wholphin.ui.detail.movie.SeriesDetailsMemory
import com.github.damontecres.wholphin.ui.detail.series.EpisodeList
import com.github.damontecres.wholphin.ui.detail.series.SeasonEpisodeIds
import com.github.damontecres.wholphin.ui.detail.series.SeriesPageType
import com.github.damontecres.wholphin.ui.detail.series.SeriesViewModel
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.successQueryResult
import com.github.damontecres.wholphin.ui.successResponse
import com.github.damontecres.wholphin.ui.toServerString
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.tvShowsApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.api.UserPolicy
import org.jellyfin.sdk.model.api.request.GetEpisodesRequest
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.util.UUID

/**
 * An episode's menu on the season page, opened before its saved tracks were read. The page's real menu, view model and
 * [ItemPlaybackRepository] on a Room database; nothing runs in the background until the test lets it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class SeriesOverviewMenuTest {
    private val dispatcher = StandardTestDispatcher()
    private val views = ViewModelStore()
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val seriesId = UUID.randomUUID()
    private val seasonId = UUID.randomUUID()
    private val sourceId = UUID.randomUUID()
    private lateinit var db: AppDatabase
    private lateinit var user: JellyfinUser
    private lateinit var model: SeriesViewModel
    private lateinit var page: SeriesOverviewFragment

    /** How long a lookup or save started now takes */
    private var readTime = 0L

    private val dtos = List(2) { episode(it + 1) }
    private val first get() = shown(0)
    private val second get() = shown(1)

    /** Video, audio 1 and 2, subtitles 3 to 5 */
    private fun episode(number: Int): BaseItemDto {
        val source = TrackExamples.builderVAASSS.buildMediaSourceInfo()
        val streams = source.mediaStreams!!.map { it.copy(title = "Track ${it.index}") }
        return BaseItemDto(
            id = UUID.randomUUID(),
            type = BaseItemKind.EPISODE,
            name = "Episode $number",
            indexNumber = number,
            parentIndexNumber = 1,
            parentId = seasonId,
            seriesId = seriesId,
            mediaSources = listOf(source.copy(id = sourceId.toServerString(), mediaStreams = streams)),
        )
    }

    private fun shown(index: Int): BaseItem = (model.state.value.episodes as EpisodeList.Success).episodes[index]!!

    @Before
    fun setUp() {
        WholphinDispatchers.configure(dispatcher)
        activity.setTheme(R.style.Theme_Wholphin)
        db =
            Room
                .inMemoryDatabaseBuilder(activity, AppDatabase::class.java)
                .allowMainThreadQueries()
                .setQueryExecutor { it.run() }
                .setTransactionExecutor { it.run() }
                .build()
        val server = JellyfinServer(UUID.randomUUID(), "test server", "http://localhost:8096", "10.11.11")
        db.serverDao().addOrUpdateServer(server)
        user =
            db.serverDao().addOrUpdateUser(
                JellyfinUser(0, UUID.randomUUID(), "test", server.id, "test", policyState = PolicyState.ADULT),
            )
        val adult =
            mockk<UserPolicy> {
                every { isDisabled } returns false
                every { maxParentalRating } returns null
            }
        val session =
            mockk<ServerRepository> {
                every { currentUser } returns user
                every { current } returns MutableStateFlow(CurrentUser(server, user))
                every { currentUserDto } returns
                    mockk<UserDto> {
                        every { id } returns user.id
                        every { policy } returns adult
                        every { configuration } returns null
                    }
                every { sessionEpoch } returns MutableStateFlow(1L)
            }
        val api =
            mockk<ApiClient> {
                every { userLibraryApi } returns
                    mockk {
                        coEvery { getItem(seriesId) } returns successResponse(BaseItemDto(id = seriesId, type = BaseItemKind.SERIES))
                    }
                every { itemsApi } returns
                    mockk {
                        coEvery { getItems(any<GetItemsRequest>()) } returns
                            successQueryResult(listOf(BaseItemDto(id = seasonId, type = BaseItemKind.SEASON, indexNumber = 1)))
                    }
                every { tvShowsApi } returns
                    mockk {
                        coEvery { getEpisodes(any<GetEpisodesRequest>()) } answers {
                            val request = firstArg<GetEpisodesRequest>()
                            successQueryResult(dtos.drop(request.startIndex ?: 0).take(request.limit ?: dtos.size), dtos.size)
                        }
                    }
            }
        val preferences = UserPreferences(AppPreferences.getDefaultInstance(), null)
        val languages = db.playbackLanguageChoiceDao()
        val tracks = StreamChoiceService(session, languages)
        val ids = SeasonEpisodeIds(seasonId, 1, null, null)
        val navigation = mockk<NavigationManager>(relaxed = true)
        every { navigation.backStack } returns
            mutableListOf(Destination.Home(), Destination.SeriesOverview(seriesId, BaseItemKind.SERIES, ids))
        model =
            SeriesViewModel(
                api = api,
                context = activity,
                serverRepository = session,
                navigationManager = navigation,
                itemPlaybackRepository = ItemPlaybackRepository(session, db.itemPlaybackDao(), languages, tracks),
                playbackLanguageChoiceDao = languages,
                seriesMemory = SeriesDetailsMemory(),
                themeSongPlayer = mockk(relaxed = true),
                favoriteWatchManager = mockk(),
                peopleFavorites = mockk { coEvery { getPeopleFor(any()) } returns emptyList() },
                trailerService = mockk(relaxed = true),
                extrasService = mockk { coEvery { getExtras(any()) } returns emptyList() },
                streamChoiceService = tracks,
                serverReportService = mockk(),
                userPreferencesService =
                    mockk<UserPreferencesService> {
                        coEvery { getCurrent() } coAnswers {
                            delay(readTime)
                            preferences
                        }
                    },
                backdropService = mockk(relaxed = true),
                seerrService = mockk(),
                mediaManagementService = mockk(relaxed = true) { every { deletedItemFlow } returns MutableSharedFlow() },
                activePlaybackRegistry = ActivePlaybackRegistry(),
                seriesId = seriesId,
                seasonEpisodeIds = ids,
                seriesPageType = SeriesPageType.OVERVIEW,
            ).also { views.put("series", it) }

        // Only what Hilt and the page's host would supply
        val fragment = SeriesOverviewFragment()
        ReflectionHelpers.setField(fragment, "viewModel\$delegate", lazyOf(model))
        page = spyk(fragment)
        every { page.requireContext() } returns activity
        every { page.preferences } returns preferences
    }

    @After
    fun tearDown() {
        views.clear()
        db.close()
        WholphinDispatchers.reset()
    }

    private suspend fun save(
        episode: BaseItem,
        audio: Int,
        subtitles: Int,
    ): ItemPlayback {
        val tracks =
            ItemPlayback(userId = user.rowId, itemId = episode.id, sourceId = sourceId, audioIndex = audio, subtitleIndex = subtitles)
        return tracks.copy(rowId = db.itemPlaybackDao().saveItem(tracks))
    }

    private suspend fun saved(episode: BaseItem): ItemPlayback? = db.itemPlaybackDao().getItem(user, episode.id)

    /** Focus moves to [index]: the page looks up its tracks, which [advanceUntilIdle] lets finish */
    private fun focus(index: Int) {
        model.position.value = model.position.value.copy(episodeRowIndex = index)
        shown(index).let { model.lookUpChosenTracks(it.id, it) }
    }

    private fun openMenu(episode: BaseItem) {
        ReflectionHelpers.callInstanceMethod<Void>(
            page,
            "episodeMenu",
            ClassParameter.from(BaseItem::class.java, episode),
            ClassParameter.from(Boolean::class.javaPrimitiveType, false),
            ClassParameter.from(Boolean::class.javaPrimitiveType, false),
        )
    }

    /** Presses the row named [text] of the dialog on top. Returns false if it has none. */
    private fun press(text: String): Boolean {
        val rows = (ShadowDialog.getLatestDialog() as MenuDialog).list.descendants.filterIsInstance<AppListItem>()
        val row = rows.firstOrNull { it.headlineView.text.toString() == text } ?: return false
        assertTrue(row.performClick())
        return true
    }

    private fun chooseAudio(track: Int): Boolean =
        press(activity.getString(R.string.choose_stream, activity.getString(R.string.audio))) && press("Track $track")

    private fun clearChoices(): Boolean = press(activity.getString(R.string.clear_track_choices))

    /** Both episodes have saved tracks; focus was on the first and just moved to the second, whose tracks aren't read yet */
    private suspend fun TestScope.moveOn(): Pair<ItemPlayback, ItemPlayback> {
        advanceUntilIdle()
        val tracks = save(first, audio = 1, subtitles = 3) to save(second, audio = 1, subtitles = 5)
        focus(0)
        advanceUntilIdle()
        assertEquals(
            tracks.first,
            model.state.value.chosenStreams
                ?.itemPlayback,
        )
        focus(1)
        return tracks
    }

    @Test
    fun `choosing a track right after moving on leaves the previous episode's tracks alone`() =
        runTest(dispatcher) {
            val (firstTracks, secondTracks) = moveOn()
            openMenu(second)
            val chosen = chooseAudio(2)
            advanceUntilIdle()
            assertEquals(firstTracks, saved(first))
            // Only the audio, if the menu offered it: the rest of the second episode's own choices are kept
            assertEquals(if (chosen) secondTracks.copy(audioIndex = 2) else secondTracks, saved(second)?.copy(rowId = secondTracks.rowId))
        }

    @Test
    fun `clearing the choices right after moving on leaves the previous episode's tracks alone`() =
        runTest(dispatcher) {
            val (firstTracks, secondTracks) = moveOn()
            openMenu(second)
            val cleared = clearChoices()
            advanceUntilIdle()
            assertEquals(firstTracks, saved(first))
            assertEquals(if (cleared) null else secondTracks, saved(second))
        }

    @Test
    fun `once an episode's tracks are read its menu changes and clears them`() =
        runTest(dispatcher) {
            val (firstTracks, secondTracks) = moveOn()
            advanceUntilIdle()
            openMenu(second)
            assertTrue(chooseAudio(2))
            advanceUntilIdle()
            assertEquals(secondTracks.copy(audioIndex = 2), saved(second))
            openMenu(second)
            assertTrue(clearChoices())
            advanceUntilIdle()
            assertNull(saved(second))
            assertEquals(firstTracks, saved(first))
        }

    @Test
    fun `an episode without saved tracks can still have one chosen`() =
        runTest(dispatcher) {
            advanceUntilIdle()
            focus(1)
            advanceUntilIdle()
            openMenu(second)
            assertTrue(chooseAudio(2))
            advanceUntilIdle()
            assertEquals(2, saved(second)?.audioIndex)
            assertNull(saved(first))
        }

    @Test
    fun `a save that finishes after focus moved on does not leave the next episode without its track choices`() =
        runTest(dispatcher) {
            advanceUntilIdle()
            focus(0)
            advanceUntilIdle()
            openMenu(first)
            readTime = 1_000L
            assertTrue(chooseAudio(2))
            runCurrent()
            readTime = 0L
            focus(1)
            advanceUntilIdle()
            val firstTracks = saved(first)
            assertEquals(2, firstTracks?.audioIndex)
            openMenu(second)
            if (!chooseAudio(1)) {
                advanceUntilIdle()
                openMenu(second)
                assertTrue(chooseAudio(1))
            }
            advanceUntilIdle()
            assertEquals(firstTracks, saved(first))
            assertEquals(1, saved(second)?.audioIndex)
        }
}
