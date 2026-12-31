package com.github.damontecres.wholphin.ui.playback

import android.app.Application
import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.PlaceholderDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.core.app.ApplicationProvider
import com.github.damontecres.wholphin.data.ItemPlaybackDao
import com.github.damontecres.wholphin.data.ItemPlaybackRepository
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.ItemPlayback
import com.github.damontecres.wholphin.data.model.JellyfinServer
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.Playlist
import com.github.damontecres.wholphin.data.model.TrackIndex
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.mpv.MpvPlayer
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.PlaybackPreferences
import com.github.damontecres.wholphin.preferences.PlayerBackend
import com.github.damontecres.wholphin.preferences.ShowNextUpWhen
import com.github.damontecres.wholphin.preferences.SkipSegmentBehavior
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.preferences.updatePlaybackPreferences
import com.github.damontecres.wholphin.services.ActivePlaybackRegistry
import com.github.damontecres.wholphin.services.DatePlayedService
import com.github.damontecres.wholphin.services.DeviceProfileService
import com.github.damontecres.wholphin.services.ImageUrlService
import com.github.damontecres.wholphin.services.KeepScreenOnService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PlayerCreation
import com.github.damontecres.wholphin.services.PlayerFactory
import com.github.damontecres.wholphin.services.PlaylistCreationResult
import com.github.damontecres.wholphin.services.PlaylistCreator
import com.github.damontecres.wholphin.services.RefreshRateService
import com.github.damontecres.wholphin.services.StreamChoiceService
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.services.VolumeService
import com.github.damontecres.wholphin.test.TestTracks
import com.github.damontecres.wholphin.test.movie
import com.github.damontecres.wholphin.test.playlist
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.successResponse
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.mediaInfoApi
import org.jellyfin.sdk.api.client.extensions.mediaSegmentsApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.api.client.extensions.videosApi
import org.jellyfin.sdk.api.operations.MediaInfoApi
import org.jellyfin.sdk.api.operations.MediaSegmentsApi
import org.jellyfin.sdk.api.operations.UserLibraryApi
import org.jellyfin.sdk.api.operations.VideosApi
import org.jellyfin.sdk.model.DeviceInfo
import org.jellyfin.sdk.model.UUID
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaSegmentDto
import org.jellyfin.sdk.model.api.MediaSegmentDtoQueryResult
import org.jellyfin.sdk.model.api.MediaSegmentType
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.PlaybackInfoResponse
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.extensions.inWholeTicks
import org.jellyfin.sdk.model.extensions.ticks
import org.junit.After
import org.junit.Assert
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.ConnectException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [30])
class PlaybackViewModelTests {
    private val testDispatcher = StandardTestDispatcher()
    private val createdViewModels = mutableListOf<PlaybackViewModel>()

    private val mockContext = mockk<Context>(relaxed = true)
    private val mockApi = mockk<ApiClient>(relaxed = true)
    private val mockNavigationManager = mockk<NavigationManager>(relaxed = true)
    private val mockPlaylistCreator = mockk<PlaylistCreator>(relaxed = true)
    private val mockItemPlaybackDao = mockk<ItemPlaybackDao>(relaxed = true)
    private val mockServerRepository = mockk<ServerRepository>(relaxed = true)
    private val mockItemPlaybackRepository = mockk<ItemPlaybackRepository>(relaxed = true)
    private val mockPlayerFactory = mockk<PlayerFactory>()
    private val mockDatePlayedService = mockk<DatePlayedService>(relaxed = true)
    private val mockDeviceInfo = mockk<DeviceInfo>(relaxed = true)
    private val mockDeviceProfileService = mockk<DeviceProfileService>(relaxed = true)
    private val mockRefreshRateService = mockk<RefreshRateService>(relaxed = true)
    private val mockStreamChoiceService = mockk<StreamChoiceService>(relaxed = true)
    private val mockUserPreferencesService = mockk<UserPreferencesService>(relaxed = true)
    private val mockImageUrlService = mockk<ImageUrlService>(relaxed = true)
    private val mockKeepScreenOnService = mockk<KeepScreenOnService>(relaxed = true)
    private val activePlaybackRegistry = ActivePlaybackRegistry()
    private val mockVolumeService = mockk<VolumeService>(relaxed = true)

    private val mockUserLibraryApi = mockk<UserLibraryApi>()
    private val mockMediaInfoApi = mockk<MediaInfoApi>()
    private val mockVideosApi = mockk<VideosApi>()
    private val mockMediaSegmentsApi = mockk<MediaSegmentsApi>()
    private val mockPlayer = mockk<Player>(relaxed = true)

    fun create(destination: Destination): PlaybackViewModel =
        PlaybackViewModel(
            context = mockContext,
            api = mockApi,
            navigationManager = mockNavigationManager,
            playlistCreator = mockPlaylistCreator,
            itemPlaybackDao = mockItemPlaybackDao,
            serverRepository = mockServerRepository,
            itemPlaybackRepository = mockItemPlaybackRepository,
            playerFactory = mockPlayerFactory,
            preloadManager = mockk(relaxed = true),
            datePlayedService = mockDatePlayedService,
            latestNextUpService = mockk(relaxed = true),
            deviceInfo = mockDeviceInfo,
            deviceProfileService = mockDeviceProfileService,
            refreshRateService = mockRefreshRateService,
            streamChoiceService = mockStreamChoiceService,
            userPreferencesService = mockUserPreferencesService,
            imageUrlService = mockImageUrlService,
            keepScreenOnService = mockKeepScreenOnService,
            activePlaybackRegistry = activePlaybackRegistry,
            volumeService = mockVolumeService,
            kidContentGuard =
                mockk {
                    coEvery { isPlaybackAllowed(any(), any()) } returns true
                    coEvery { playbackPermit(any(), any()) } answers { KidContentGuard.PlaybackPermit(secondArg(), 0) }
                    every { isCurrent(any()) } returns true
                },
            diagnosticsRecorder =
                com.github.damontecres.wholphin.services
                    .PlaybackDiagnosticsRecorder(),
            destination = destination,
        ).also { createdViewModels.add(it) }

    private fun setupPreferences(block: PlaybackPreferences.Builder.() -> Unit) {
        val appPrefs = AppPreferences.getDefaultInstance().updatePlaybackPreferences(block)
        val prefs = UserPreferences(appPrefs, null)
        coEvery { mockUserPreferencesService.getCurrent() } returns prefs
    }

    private val serverId = UUID.randomUUID()
    private val userId = UUID.randomUUID()
    private val server =
        JellyfinServer(serverId, "test server", "http://localhost:8096", "10.11.11")
    private val user =
        JellyfinUser(
            rowId = 1,
            id = userId,
            serverId = serverId,
            name = "test-user",
            accessToken = "token",
            pin = "1234",
        )
    private val userDto =
        UserDto(
            id = userId,
            name = "test-user",
            serverName = "test server",
            hasPassword = true,
            hasConfiguredPassword = true,
            hasConfiguredEasyPassword = false,
        )

    private val mediaSource =
        TestTracks
            .Builder()
            .addVideo()
            .addAudio()
            .addSubtitle()
            .buildMediaSourceInfo()

    private val playSessionId = "playsessionid12345"
    private val videoStreamUrl = "http://localhost:8096/video/stream"

    @OptIn(ExperimentalCoroutinesApi::class)
    @Before
    fun setUp() {
        WholphinDispatchers.configure(testDispatcher)

        every { mockApi.userLibraryApi } returns mockUserLibraryApi
        every { mockApi.mediaInfoApi } returns mockMediaInfoApi
        every { mockApi.videosApi } returns mockVideosApi
        every { mockApi.mediaSegmentsApi } returns mockMediaSegmentsApi

        coEvery { mockMediaInfoApi.getPostedPlaybackInfo(any(), any()) } returns
            successResponse(
                PlaybackInfoResponse(
                    mediaSources = listOf(mediaSource),
                    playSessionId = playSessionId,
                ),
            )

        every {
            mockVideosApi.getVideoStreamUrl(
                itemId = any(),
                mediaSourceId = mediaSource.id,
                static = true,
                tag = mediaSource.eTag,
                playSessionId = playSessionId,
            )
        } returns videoStreamUrl

        coEvery { mockServerRepository.currentUser } returns user
        coEvery { mockServerRepository.currentUserDto } returns userDto
        // A relaxed mock returns a bare Object for the generic StateFlow (v1.2.46 Next Up re-engage reads it)
        every { mockServerRepository.current } returns kotlinx.coroutines.flow.MutableStateFlow(null)

        coEvery { mockItemPlaybackDao.getItem(user, any()) } returns null
        coEvery { mockStreamChoiceService.chooseSource(any(), any()) } returns mediaSource
        coEvery { mockStreamChoiceService.getPlaybackLanguageChoice(any()) } returns null
        coEvery { mockPlayerFactory.createVideoPlayer(any(), any()) } returns
            PlayerCreation(mockPlayer)
        every { mockPlayerFactory.createMediaSession(any()) } returns mockk(relaxed = true)

        coEvery {
            mockStreamChoiceService.chooseAudioStream(
                source = mediaSource,
                any(),
                any(),
                any(),
                any(),
            )
        } returns mediaSource.mediaStreams!!.first { it.type == MediaStreamType.AUDIO }

        coEvery {
            mockStreamChoiceService.chooseSubtitleStream(
                source = mediaSource,
                any(),
                any(),
                any(),
                any(),
                any(),
            )
        } returns mediaSource.mediaStreams!!.first { it.type == MediaStreamType.SUBTITLE }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @After
    fun tearDown() {
        createdViewModels.forEach { vm ->
            vm.release()
            vm.viewModelScope.cancel()
        }
        createdViewModels.clear()
        WholphinDispatchers.reset()
    }

    // Test data
    val playlist = playlist()
    val movie = movie(name = "Test Movie 1")
    val movie2 = movie(name = "Test Movie 2")
    val movie3 = movie(name = "Test Movie 3")
    val playlistItems =
        Playlist.fromMedia(listOf(BaseItem(movie), BaseItem(movie2), BaseItem(movie3)))
    val introSegmentMovie2 =
        MediaSegmentDto(
            id = UUID.randomUUID(),
            itemId = movie2.id,
            type = MediaSegmentType.INTRO,
            startTicks = 5.seconds.inWholeTicks,
            endTicks = 10.seconds.inWholeTicks,
        )
    val segments =
        MediaSegmentDtoQueryResult(
            items = listOf(introSegmentMovie2),
            totalRecordCount = 1,
            startIndex = 0,
        )
    // END test data

    /**
     * Create the [PlaybackViewModel] and wait for its init job to complete
     *
     * Throws an exception if the job throws one
     */
    @OptIn(InternalCoroutinesApi::class)
    private suspend fun TestScope.createViewModel(destination: Destination): PlaybackViewModel {
        val viewModel = create(destination)
        testScheduler.advanceUntilIdle()
        viewModel.initJob.join()
        viewModel.initJob
            .getCancellationException()
            .cause
            ?.let { throw it }
        (viewModel.state.value.loading as? LoadingState.Error)?.exception?.let { throw it }
        return viewModel
    }

    @Test
    fun `Starting from the beginning never asks the server for intros`() =
        runTest(testDispatcher) {
            val movie = movie()
            setupPreferences {
            }
            coEvery { mockUserLibraryApi.getItem(movie.id) } returns successResponse(movie)

            val viewModel = createViewModel(Destination.Playback(movie.id, 0L))

            coVerify(exactly = 0) { mockUserLibraryApi.getIntros(any(), any()) }
            val mediaItem = slot<MediaItem>()
            verify(exactly = 1) { mockPlayer.setMediaItem(capture(mediaItem), any<Long>()) }
            Assert.assertEquals(movie.id.toString(), mediaItem.captured.mediaId)
            viewModel.state.value.also { state ->
                Assert.assertEquals(LoadingState.Success, state.loading)
                Assert.assertEquals(mediaSource.id, state.currentMediaInfo.sourceId)
            }
        }

    @Test
    fun `Play explicit queue from a remote request`() =
        runTest(testDispatcher) {
            setupPreferences {
            }
            coEvery { mockUserLibraryApi.getItem(movie2.id) } returns successResponse(movie2)
            coEvery { mockPlaylistCreator.createFromIds(listOf(movie2.id, movie3.id)) } returns
                PlaylistCreationResult.Success(Playlist.fromMedia(listOf(BaseItem(movie2), BaseItem(movie3))))

            val viewModel =
                createViewModel(
                    Destination.Playback(
                        itemId = movie2.id,
                        positionMs = 0L,
                        itemIds = listOf(movie.id, movie2.id, movie3.id),
                        startIndex = 1,
                    ),
                )

            val mediaItem = slot<MediaItem>()
            verify(exactly = 1) { mockPlayer.setMediaItem(capture(mediaItem), any<Long>()) }
            Assert.assertEquals(movie2.id.toString(), mediaItem.captured.mediaId)
            viewModel.state.value.also { state ->
                Assert.assertEquals(LoadingState.Success, state.loading)
                Assert.assertEquals(listOf(movie2.id, movie3.id), state.playlist.items.map { it.id })
                Assert.assertEquals(0, state.playlistIndex)
            }
            // The contextual queue must not be appended to an explicit one
            coVerify(exactly = 0) {
                mockPlaylistCreator.createFrom(any(), any(), any(), any(), any(), any())
            }
        }

    @Test
    fun `Requested streams take precedence over saved choices`() =
        runTest(testDispatcher) {
            setupPreferences {
            }
            coEvery { mockUserLibraryApi.getItem(movie.id) } returns successResponse(movie)
            val saved = ItemPlayback(userId = user.rowId, itemId = movie.id, sourceId = UUID.randomUUID(), audioIndex = 9)
            coEvery { mockItemPlaybackDao.getItem(user, movie.id) } returns saved

            createViewModel(
                Destination.Playback(
                    itemId = movie.id,
                    positionMs = 0L,
                    audioStreamIndex = 2,
                    subtitleStreamIndex = -1,
                ),
            )

            val itemPlayback = slot<ItemPlayback?>()
            coVerify(exactly = 1) { mockStreamChoiceService.chooseSource(any(), captureNullable(itemPlayback)) }
            val captured = itemPlayback.captured
            Assert.assertNotNull(captured)
            Assert.assertEquals(2, captured!!.audioIndex)
            Assert.assertEquals(TrackIndex.DISABLED, captured.subtitleIndex)
            Assert.assertNull(captured.sourceId)
        }

    @Test
    fun `Remote enqueue inserts after the current item or at the end`() =
        runTest(testDispatcher) {
            setupForPlaylist()
            val viewModel = createViewModel(Destination.PlaybackList(playlist.id))
            val handler = activePlaybackRegistry.active.value
            Assert.assertNotNull("Playback should register for remote control", handler)

            val next = movie(name = "Play next")
            val last = movie(name = "Play last")
            coEvery { mockPlaylistCreator.createFromIds(listOf(next.id)) } returns
                PlaylistCreationResult.Success(Playlist.fromMedia(listOf(BaseItem(next))))
            coEvery { mockPlaylistCreator.createFromIds(listOf(last.id)) } returns
                PlaylistCreationResult.Success(Playlist.fromMedia(listOf(BaseItem(last))))

            handler!!.enqueue(listOf(next.id), playNext = true)
            handler.enqueue(listOf(last.id), playNext = false)
            testScheduler.advanceUntilIdle()

            Assert.assertEquals(
                listOf(movie.id, next.id, movie2.id, movie3.id, last.id),
                viewModel.state.value.playlist.items
                    .map { it.id },
            )
            Assert.assertEquals(0, viewModel.state.value.playlistIndex)

            viewModel.release()
            Assert.assertNull("Releasing should unregister", activePlaybackRegistry.active.value)
        }

    /**
     * A real ExoPlayer with nothing to load from, so it stays in the state the app left it in. Forwarded, because the app
     * samples diagnostics from an ExoPlayer for as long as it lives, which the test's clock would wait for forever.
     */
    private fun exoPlayer(): Player {
        val context: Context = ApplicationProvider.getApplicationContext()
        val player =
            ExoPlayer
                .Builder(context)
                .setMediaSourceFactory(DefaultMediaSourceFactory(DataSource.Factory { PlaceholderDataSource.INSTANCE }))
                .build()
        return ForwardingPlayer(player).also {
            coEvery { mockPlayerFactory.createVideoPlayer(any(), any()) } returns PlayerCreation(it)
        }
    }

    /** The server offers [source] for [movie], with the tracks chosen by [audio] and [subtitle] */
    private fun setupTracks(
        source: MediaSourceInfo,
        audio: Int,
        subtitle: Int?,
    ) {
        coEvery { mockUserLibraryApi.getItem(movie.id) } returns successResponse(movie)
        coEvery { mockStreamChoiceService.chooseSource(any(), any()) } returns source
        coEvery { mockStreamChoiceService.chooseAudioStream(any(), any(), any(), any(), any()) } returns source.mediaStreams!![audio]
        coEvery { mockStreamChoiceService.chooseSubtitleStream(any(), any(), any(), any(), any(), any()) } returns
            subtitle?.let { source.mediaStreams!![it] }
        coEvery { mockStreamChoiceService.resolveSubtitleIndex(any(), any(), any(), any(), any()) } answers { arg(3) }
        every { mockApi.createUrl(any(), any(), any(), any()) } answers { "http://localhost:8096" + firstArg<String>() }
        offer(source)
    }

    private fun offer(source: MediaSourceInfo) {
        coEvery { mockMediaInfoApi.getPostedPlaybackInfo(any(), any()) } returns
            successResponse(PlaybackInfoResponse(mediaSources = listOf(source), playSessionId = playSessionId))
    }

    private val transcoded =
        TestTracks
            .Builder()
            .addVideo()
            .addAudio(2)
            .buildMediaSourceInfo()
            .copy(supportsDirectPlay = false, supportsDirectStream = false, transcodingUrl = "/videos/master.m3u8")

    @Test
    fun `Changing the audio of a converted video keeps it playing at the same position`() =
        runTest(testDispatcher) {
            setupPreferences { }
            setupTracks(transcoded, audio = 1, subtitle = null)
            val player = exoPlayer()
            val viewModel = createViewModel(Destination.Playback(movie.id, 0L))
            val before = player.currentMediaItem
            player.seekTo(90_000)

            offer(transcoded.copy(transcodingUrl = "/videos/master.m3u8?AudioStreamIndex=2"))
            viewModel.changeAudioStream(2)
            testScheduler.advanceUntilIdle()

            Assert.assertNotEquals(before, player.currentMediaItem)
            Assert.assertEquals(Player.STATE_BUFFERING, player.playbackState)
            Assert.assertTrue(player.playWhenReady)
            Assert.assertEquals(90_000, player.currentPosition)
        }

    @Test
    fun `Changing the audio of a paused converted video leaves it paused and ready to resume`() =
        runTest(testDispatcher) {
            setupPreferences { }
            setupTracks(transcoded, audio = 1, subtitle = null)
            val player = exoPlayer()
            val viewModel = createViewModel(Destination.Playback(movie.id, 0L))
            player.seekTo(90_000)
            player.pause()

            viewModel.changeAudioStream(2)
            testScheduler.advanceUntilIdle()

            Assert.assertEquals(Player.STATE_BUFFERING, player.playbackState)
            Assert.assertFalse(player.playWhenReady)
            Assert.assertEquals(90_000, player.currentPosition)
        }

    @Test
    fun `Choosing an external subtitle keeps the video playing at the same position`() =
        runTest(testDispatcher) {
            val source =
                TestTracks
                    .Builder()
                    .addVideo()
                    .addAudio()
                    .addExternalSubtitle()
                    .buildMediaSourceInfo()
                    .let { it.copy(mediaStreams = it.mediaStreams!!.map { stream -> stream.copy(deliveryUrl = "/subtitle.srt") }) }
            setupPreferences { }
            setupTracks(source, audio = 1, subtitle = null)
            val player = exoPlayer()
            val viewModel = createViewModel(Destination.Playback(movie.id, 0L))
            player.seekTo(90_000)

            viewModel.changeSubtitleStream(2)
            testScheduler.advanceUntilIdle()

            Assert.assertEquals(
                "http://localhost:8096/subtitle.srt",
                player.currentMediaItem!!
                    .localConfiguration!!
                    .subtitleConfigurations
                    .single()
                    .uri
                    .toString(),
            )
            Assert.assertEquals(Player.STATE_BUFFERING, player.playbackState)
            Assert.assertTrue(player.playWhenReady)
            Assert.assertEquals(90_000, player.currentPosition)
        }

    /** mpv pauses when it stops, and loading another file does not start it again */
    private fun mpvPlayer(): MpvPlayer {
        var playing = false
        val player = mockk<MpvPlayer>(relaxed = true)
        every { player.playWhenReady } answers { playing }
        every { player.playWhenReady = any() } answers { playing = firstArg() }
        every { player.play() } answers { playing = true }
        every { player.pause() } answers { playing = false }
        every { player.stop() } answers { playing = false }
        every { player.currentTracks } returns Tracks.EMPTY
        every { player.trackSelectionParameters } returns TrackSelectionParameters.DEFAULT
        every { player.currentPosition } returns 90_000
        coEvery { mockPlayerFactory.createVideoPlayer(any(), any()) } returns PlayerCreation(player)
        return player
    }

    @Test
    fun `Changing the audio in mpv keeps playing or paused as it was`() =
        runTest(testDispatcher) {
            setupPreferences { playerBackend = PlayerBackend.MPV }
            setupTracks(transcoded, audio = 1, subtitle = null)
            val player = mpvPlayer()
            val viewModel = createViewModel(Destination.Playback(movie.id, 0L))
            Assert.assertTrue(player.playWhenReady)

            viewModel.changeAudioStream(2)
            testScheduler.advanceUntilIdle()
            verify(exactly = 1) { player.setMediaItem(any(), 90_000L) }
            Assert.assertTrue(player.playWhenReady)

            player.pause()
            viewModel.changeAudioStream(1)
            testScheduler.advanceUntilIdle()
            verify(exactly = 2) { player.setMediaItem(any(), 90_000L) }
            Assert.assertFalse(player.playWhenReady)
        }

    @Test
    fun `Tracks inside a video that plays directly change without loading it again`() =
        runTest(testDispatcher) {
            val tracks =
                TestTracks
                    .Builder()
                    .addVideo()
                    .addAudio(2)
                    .addSubtitle(2)
            val source = tracks.buildMediaSourceInfo()
            setupPreferences { }
            setupTracks(source, audio = 1, subtitle = 3)
            every { mockPlayer.currentTracks } returns tracks.buildForExoPlayer().toTracks()
            every { mockPlayer.trackSelectionParameters } returns TrackSelectionParameters.DEFAULT
            val viewModel = createViewModel(Destination.Playback(movie.id, 0L))
            verify(exactly = 1) { mockPlayer.setMediaItem(any(), any<Long>()) }
            clearMocks(mockPlayer, answers = false)

            viewModel.changeAudioStream(2)
            testScheduler.advanceUntilIdle()
            viewModel.changeSubtitleStream(4)
            testScheduler.advanceUntilIdle()

            verify(exactly = 2) { mockPlayer.trackSelectionParameters = any() }
            verify(exactly = 0) {
                mockPlayer.stop()
                mockPlayer.setMediaItem(any(), any<Long>())
                mockPlayer.prepare()
                mockPlayer.play()
                mockPlayer.pause()
                mockPlayer.playWhenReady = any()
            }
        }

    private fun setupForPlaylist() {
        coEvery { mockUserLibraryApi.getItem(playlist.id, any()) } returns
            successResponse(playlist)
        coEvery {
            mockPlaylistCreator.createFrom(
                item = playlist,
                startIndex = any(),
                sortAndDirection = any(),
                shuffled = any(),
                recursive = any(),
                filter = any(),
            )
        } returns PlaylistCreationResult.Success(playlistItems)
    }

    /** The player's queue for [item], opened by its id alone (a deep link, Play On) */
    private suspend fun TestScope.queueFor(
        item: BaseItemDto,
        queue: List<BaseItemDto>,
    ): List<UUID> {
        setupPreferences { }
        coEvery { mockUserLibraryApi.getItem(item.id) } returns successResponse(item)
        coEvery { mockPlaylistCreator.createFrom(item, any(), any(), any(), any(), any(), any()) } returns
            PlaylistCreationResult.Success(Playlist.fromMedia(queue.map { BaseItem(it) }))
        val viewModel = createViewModel(Destination.Playback(item.id, 0L))
        Assert.assertEquals(LoadingState.Success, viewModel.state.value.loading)
        return viewModel.state.value.playlist.items
            .map { it.id }
    }

    @Test
    fun `A playlist opened by its id plays each video once`() =
        runTest(testDispatcher) {
            Assert.assertEquals(listOf(movie.id, movie2.id), queueFor(playlist, listOf(movie, movie2)))
        }

    @Test
    fun `A movie or an episode opened by its id still queues its next parts and episodes`() =
        runTest(testDispatcher) {
            val next = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.EPISODE)
            val episode = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.EPISODE)
            Assert.assertEquals(listOf(episode.id, next.id), queueFor(episode, listOf(episode, next)))
            Assert.assertEquals(listOf(movie.id, movie2.id), queueFor(movie, listOf(movie, movie2)))
        }

    /** Opens [destination] and lets it settle without throwing what its start failed with */
    private fun TestScope.open(destination: Destination): PlaybackViewModel {
        val viewModel = create(destination)
        testScheduler.advanceUntilIdle()
        return viewModel
    }

    @Test
    fun `A video that can't be looked up shows the error and the next one plays`() =
        runTest(testDispatcher) {
            setupPreferences { }
            val offline = ConnectException("offline")
            coEvery { mockUserLibraryApi.getItem(movie.id) } throws offline
            coEvery { mockUserLibraryApi.getItem(movie2.id) } returns successResponse(movie2)

            val failed = open(Destination.Playback(movie.id, 0L)).state.value.loading
            Assert.assertTrue("Still $failed", failed is LoadingState.Error)
            Assert.assertEquals(offline, (failed as LoadingState.Error).exception)

            Assert.assertEquals(LoadingState.Success, open(Destination.Playback(movie2.id, 0L)).state.value.loading)
        }

    @Test
    fun `A failure to queue what comes next leaves the video playing`() =
        runTest(testDispatcher) {
            setupPreferences { }
            coEvery { mockUserLibraryApi.getItem(movie.id) } returns successResponse(movie)
            coEvery { mockPlaylistCreator.createFrom(any(), any(), any(), any(), any(), any(), any()) } throws
                ConnectException("offline")
            Assert.assertEquals(LoadingState.Success, open(Destination.Playback(movie.id, 0L)).state.value.loading)
        }

    @Test
    fun `Leaving while a video is looked up is not an error`() =
        runTest(testDispatcher) {
            setupPreferences { }
            coEvery { mockUserLibraryApi.getItem(movie.id) } coAnswers { awaitCancellation() }
            val viewModel = open(Destination.Playback(movie.id, 0L))
            viewModel.viewModelScope.cancel()
            testScheduler.advanceUntilIdle()
            Assert.assertFalse(viewModel.state.value.loading is LoadingState.Error)
        }

    @Test
    fun `Play next up`() =
        runTest(testDispatcher) {
            setupForPlaylist()

            val viewModel = createViewModel(Destination.PlaybackList(playlist.id))

            viewModel.state.value.also { state ->
                Assert.assertEquals(playlistItems.items, state.playlist.items)
                Assert.assertEquals(0, state.playlistIndex)
            }

            viewModel.playNextUp()
            testScheduler.advanceUntilIdle()

            viewModel.state.value.also { state ->
                Assert.assertEquals(1, state.playlistIndex)
            }

            val mediaItem = slot<MediaItem>()
            val mediaItem2 = slot<MediaItem>()
            verifyOrder {
                mockPlayer.setMediaItem(capture(mediaItem), any<Long>())
                mockPlayer.setMediaItem(capture(mediaItem2), any<Long>())
            }
            Assert.assertEquals(movie.id.toString(), mediaItem.captured.mediaId)
            Assert.assertEquals(movie2.id.toString(), mediaItem2.captured.mediaId)
        }

    @Test
    fun `Play previous`() =
        runTest(testDispatcher) {
            setupForPlaylist()

            val viewModel = createViewModel(Destination.PlaybackList(playlist.id))

            viewModel.state.value.also { state ->
                Assert.assertEquals(playlistItems.items, state.playlist.items)
                Assert.assertEquals(0, state.playlistIndex)
            }

            viewModel.playNextUp()
            testScheduler.advanceUntilIdle()
            viewModel.playNextUp()
            testScheduler.advanceUntilIdle()

            viewModel.state.value.also { state ->
                Assert.assertEquals(2, state.playlistIndex)
            }

            viewModel.playPrevious()
            testScheduler.advanceUntilIdle()

            viewModel.state.value.also { state ->
                Assert.assertEquals(1, state.playlistIndex)
            }

            val mediaItems = mutableListOf<MediaItem>()
            verify(exactly = 4) {
                mockPlayer.setMediaItem(withArg { mediaItems.add(it) }, any<Long>())
            }
            Assert.assertEquals(4, mediaItems.size)
            Assert.assertEquals(movie.id.toString(), mediaItems[0].mediaId)
            Assert.assertEquals(movie2.id.toString(), mediaItems[1].mediaId)
            Assert.assertEquals(movie3.id.toString(), mediaItems[2].mediaId)
            Assert.assertEquals(movie2.id.toString(), mediaItems[3].mediaId)
        }

    @OptIn(InternalCoroutinesApi::class)
    @Test
    fun `Show next up at end of playback`() =
        runTest(testDispatcher) {
            setupForPlaylist()
            setupPreferences {
                showNextUpWhen = ShowNextUpWhen.END_OF_PLAYBACK
            }

            val viewModel = createViewModel(Destination.PlaybackList(playlist.id))

            viewModel.state.value.also { state ->
                Assert.assertEquals(playlistItems.items, state.playlist.items)
                Assert.assertEquals(0, state.playlistIndex)
                Assert.assertNull(state.nextUp)
            }

            viewModel.onPlaybackStateChanged(Player.STATE_ENDED)
            testScheduler.advanceUntilIdle()

            viewModel.state.value.also { state ->
                Assert.assertEquals(movie2, state.nextUp?.data)
            }
        }

    @Test
    fun `Show next up never with automatic play`() =
        runTest(testDispatcher) {
            setupForPlaylist()
            setupPreferences {
                showNextUpWhen = ShowNextUpWhen.NEXT_UP_NEVER
                autoPlayNext = true
            }

            val viewModel = createViewModel(Destination.PlaybackList(playlist.id))

            viewModel.state.value.also { state ->
                Assert.assertEquals(playlistItems.items, state.playlist.items)
                Assert.assertEquals(0, state.playlistIndex)
                Assert.assertNull(state.nextUp)
            }

            viewModel.onPlaybackStateChanged(Player.STATE_ENDED)
            testScheduler.advanceUntilIdle()

            viewModel.state.value.also { state ->
                Assert.assertNull(state.nextUp)
                Assert.assertTrue(state.hasNext)
            }
            verify(exactly = 0) { mockNavigationManager.goBack() }
        }

    @Test
    fun `Show next up never without automatic play`() =
        runTest(testDispatcher) {
            setupForPlaylist()
            setupPreferences {
                showNextUpWhen = ShowNextUpWhen.NEXT_UP_NEVER
                autoPlayNext = false
            }

            val viewModel = createViewModel(Destination.PlaybackList(playlist.id))

            viewModel.state.value.also { state ->
                Assert.assertEquals(playlistItems.items, state.playlist.items)
                Assert.assertEquals(0, state.playlistIndex)
                Assert.assertNull(state.nextUp)
            }

            viewModel.onPlaybackStateChanged(Player.STATE_ENDED)
            testScheduler.advanceUntilIdle()

            viewModel.state.value.also { state ->
                Assert.assertNull(state.nextUp)
                Assert.assertTrue(state.hasNext)
            }
            verify(exactly = 1) { mockNavigationManager.goBack() }
        }

    @Test
    fun `Playback ends with no next up`() =
        runTest(testDispatcher) {
            setupForPlaylist()
            setupPreferences {
                showNextUpWhen = ShowNextUpWhen.END_OF_PLAYBACK
                autoPlayNext = false
            }

            val viewModel = createViewModel(Destination.PlaybackList(playlist.id))

            viewModel.state.value.also { state ->
                Assert.assertEquals(playlistItems.items, state.playlist.items)
                Assert.assertEquals(0, state.playlistIndex)
                Assert.assertNull(state.nextUp)
            }
            viewModel.playNextUp()
            viewModel.playNextUp()
            testScheduler.runCurrent()

            viewModel.onPlaybackStateChanged(Player.STATE_ENDED)
            testScheduler.runCurrent()

            viewModel.state.value.also { state ->
                Assert.assertNull(state.nextUp)
                Assert.assertFalse(state.hasNext)
            }
            verify(exactly = 1) { mockNavigationManager.goBack() }
        }

    @Test
    fun playItemInPlaylist() =
        runTest(testDispatcher) {
            setupForPlaylist()
            setupPreferences {
            }

            val viewModel = createViewModel(Destination.PlaybackList(playlist.id))

            viewModel.state.value.also { state ->
                Assert.assertEquals(playlistItems.items, state.playlist.items)
                Assert.assertEquals(0, state.playlistIndex)
                Assert.assertNull(state.nextUp)
            }

            viewModel.playItemInPlaylist(BaseItem(movie3))
            testScheduler.advanceUntilIdle()

            viewModel.state.value.also { state ->
                Assert.assertEquals(2, state.playlistIndex)
                Assert.assertNull(state.nextUp)
            }
            val mediaItem = slot<MediaItem>()
            val mediaItem2 = slot<MediaItem>()
            verifyOrder {
                mockPlayer.setMediaItem(capture(mediaItem), any<Long>())
                mockPlayer.setMediaItem(capture(mediaItem2), any<Long>())
            }
            Assert.assertEquals(movie.id.toString(), mediaItem.captured.mediaId)
            Assert.assertEquals(movie3.id.toString(), mediaItem2.captured.mediaId)
        }

    @Test
    fun `Media segments auto skip`() =
        runTest(testDispatcher, timeout = 8.seconds) {
            setupForPlaylist()
            setupPreferences {
                skipIntros = SkipSegmentBehavior.AUTO_SKIP
            }

            coEvery { mockMediaSegmentsApi.getItemSegments(movie.id) } returns
                successResponse(MediaSegmentDtoQueryResult(emptyList(), 0, 0))
            coEvery { mockMediaSegmentsApi.getItemSegments(movie2.id) } returns
                successResponse(segments)

            val viewModel = createViewModel(Destination.PlaybackList(playlist.id))

            viewModel.state.value.also { state ->
                Assert.assertNull(state.currentSegment)
            }

            every { mockPlayer.currentPosition } returns 5.5.seconds.inWholeMilliseconds

            try {
                // TODO better testability
                // This will start an infinite loop
                viewModel.playNextUp()
                testScheduler.advanceTimeBy(1500.milliseconds)

                viewModel.state.value.also { state ->
                    Assert.assertEquals(introSegmentMovie2, state.currentSegment?.segment)
                    Assert.assertTrue(state.currentSegment?.interacted == true)
                }
                verify(exactly = 1) {
                    // Verify only skipping a single time
                    mockPlayer.seekTo(introSegmentMovie2.endTicks.ticks.inWholeMilliseconds + 1)
                }
            } finally {
                viewModel.segmentJob?.cancel()
            }
        }

    @Test
    fun `Media segment ask to skip`() =
        runTest(testDispatcher, timeout = 8.seconds) {
            setupForPlaylist()
            setupPreferences {
                skipIntros = SkipSegmentBehavior.ASK_TO_SKIP
            }

            coEvery { mockMediaSegmentsApi.getItemSegments(movie.id) } returns
                successResponse(MediaSegmentDtoQueryResult(emptyList(), 0, 0))
            coEvery { mockMediaSegmentsApi.getItemSegments(movie2.id) } returns
                successResponse(segments)

            val viewModel = createViewModel(Destination.PlaybackList(playlist.id))

            viewModel.state.value.also { state ->
                Assert.assertNull(state.currentSegment)
            }

            every { mockPlayer.currentPosition } returns 5.5.seconds.inWholeMilliseconds

            try {
                // TODO better testability
                // This will start an infinite loop
                viewModel.playNextUp()
                testScheduler.advanceTimeBy(1000.milliseconds)

                viewModel.state.value.also { state ->
                    Assert.assertEquals(introSegmentMovie2, state.currentSegment?.segment)
                    Assert.assertTrue(state.currentSegment?.interacted == false)
                }
                verify(exactly = 0) { mockPlayer.seekTo(any()) }
            } finally {
                viewModel.segmentJob?.cancel()
            }
        }

    @Test
    fun `Media segment ask to skip and clicked`() =
        runTest(testDispatcher, timeout = 8.seconds) {
            setupForPlaylist()
            setupPreferences {
                skipIntros = SkipSegmentBehavior.ASK_TO_SKIP
            }

            coEvery { mockMediaSegmentsApi.getItemSegments(movie.id) } returns
                successResponse(MediaSegmentDtoQueryResult(emptyList(), 0, 0))
            coEvery { mockMediaSegmentsApi.getItemSegments(movie2.id) } returns
                successResponse(segments)

            val viewModel = createViewModel(Destination.PlaybackList(playlist.id))

            viewModel.state.value.also { state ->
                Assert.assertNull(state.currentSegment)
            }

            every { mockPlayer.currentPosition } returns 5.5.seconds.inWholeMilliseconds

            try {
                // TODO better testability
                // This will start an infinite loop
                viewModel.playNextUp()
                testScheduler.advanceTimeBy(1000.milliseconds)

                viewModel.state.value.also { state ->
                    Assert.assertEquals(introSegmentMovie2, state.currentSegment?.segment)
                    Assert.assertTrue(state.currentSegment?.interacted == false)
                }
                verify(exactly = 0) { mockPlayer.seekTo(any()) }

                viewModel.updateSegment(introSegmentMovie2.id, false)
                every { mockPlayer.currentPosition } returns introSegmentMovie2.endTicks.ticks.inWholeMilliseconds + 1
                testScheduler.advanceTimeBy(10.milliseconds)
                viewModel.state.value.also { state ->
                    Assert.assertNull(state.currentSegment)
                }
                verify(exactly = 1) {
                    // Verify only skipping a single time
                    mockPlayer.seekTo(introSegmentMovie2.endTicks.ticks.inWholeMilliseconds + 1)
                }
            } finally {
                viewModel.segmentJob?.cancel()
            }
        }

    @Test
    fun `Media segment ask to skip and dismissed`() =
        runTest(testDispatcher, timeout = 8.seconds) {
            setupForPlaylist()
            setupPreferences {
                skipIntros = SkipSegmentBehavior.ASK_TO_SKIP
            }

            coEvery { mockMediaSegmentsApi.getItemSegments(movie.id) } returns
                successResponse(MediaSegmentDtoQueryResult(emptyList(), 0, 0))
            coEvery { mockMediaSegmentsApi.getItemSegments(movie2.id) } returns
                successResponse(segments)

            val viewModel = createViewModel(Destination.PlaybackList(playlist.id))

            viewModel.state.value.also { state ->
                Assert.assertNull(state.currentSegment)
            }

            every { mockPlayer.currentPosition } returns 5.5.seconds.inWholeMilliseconds

            try {
                // TODO better testability
                // This will start an infinite loop
                viewModel.playNextUp()
                testScheduler.advanceTimeBy(1000.milliseconds)

                viewModel.state.value.also { state ->
                    Assert.assertEquals(introSegmentMovie2, state.currentSegment?.segment)
                    Assert.assertTrue(state.currentSegment?.interacted == false)
                }

                viewModel.updateSegment(introSegmentMovie2.id, true)
                testScheduler.advanceTimeBy(10.milliseconds)
                viewModel.state.value.also { state ->
                    Assert.assertEquals(introSegmentMovie2, state.currentSegment?.segment)
                    Assert.assertTrue(state.currentSegment?.interacted == true)
                }

                // Never skipped
                verify(exactly = 0) { mockPlayer.seekTo(any()) }
            } finally {
                viewModel.segmentJob?.cancel()
            }
        }

    @Test
    fun `Media segment ignore`() =
        runTest(testDispatcher, timeout = 8.seconds) {
            setupForPlaylist()
            setupPreferences {
                skipIntros = SkipSegmentBehavior.IGNORE
            }

            coEvery { mockMediaSegmentsApi.getItemSegments(movie.id) } returns
                successResponse(MediaSegmentDtoQueryResult(emptyList(), 0, 0))
            coEvery { mockMediaSegmentsApi.getItemSegments(movie2.id) } returns
                successResponse(segments)

            val viewModel = createViewModel(Destination.PlaybackList(playlist.id))

            viewModel.state.value.also { state ->
                Assert.assertNull(state.currentSegment)
            }

            every { mockPlayer.currentPosition } returns 5.5.seconds.inWholeMilliseconds

            try {
                // TODO better testability
                // This will start an infinite loop
                viewModel.playNextUp()
                testScheduler.advanceTimeBy(1000.milliseconds)

                viewModel.state.value.also { state ->
                    Assert.assertNull(state.currentSegment)
                }
                verify(exactly = 0) { mockPlayer.seekTo(any()) }
            } finally {
                viewModel.segmentJob?.cancel()
            }
        }

    @Test
    fun `Media segment not at current position`() =
        runTest(testDispatcher, timeout = 8.seconds) {
            setupForPlaylist()
            setupPreferences {
                skipIntros = SkipSegmentBehavior.AUTO_SKIP
            }

            coEvery { mockMediaSegmentsApi.getItemSegments(movie.id) } returns
                successResponse(MediaSegmentDtoQueryResult(emptyList(), 0, 0))
            coEvery { mockMediaSegmentsApi.getItemSegments(movie2.id) } returns
                successResponse(segments)

            val viewModel = createViewModel(Destination.PlaybackList(playlist.id))

            viewModel.state.value.also { state ->
                Assert.assertNull(state.currentSegment)
            }

            every { mockPlayer.currentPosition } returns 2.5.seconds.inWholeMilliseconds

            try {
                // TODO better testability
                // This will start an infinite loop
                viewModel.playNextUp()
                testScheduler.advanceTimeBy(1000.milliseconds)

                viewModel.state.value.also { state ->
                    Assert.assertNull(state.currentSegment)
                }
                verify(exactly = 0) { mockPlayer.seekTo(any()) }
            } finally {
                viewModel.segmentJob?.cancel()
            }
        }
}
