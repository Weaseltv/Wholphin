package com.github.damontecres.wholphin.ui.detail.series

import android.content.Context
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.ChosenStreams
import com.github.damontecres.wholphin.data.ExtrasItem
import com.github.damontecres.wholphin.data.ItemPlaybackRepository
import com.github.damontecres.wholphin.data.PlaybackLanguageChoiceDao
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.TrackChoiceFreshness
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.DiscoverItem
import com.github.damontecres.wholphin.data.model.ItemPlayback
import com.github.damontecres.wholphin.data.model.Person
import com.github.damontecres.wholphin.data.model.PlaybackLanguageChoice
import com.github.damontecres.wholphin.data.model.Trailer
import com.github.damontecres.wholphin.data.model.coversEpisodeNumber
import com.github.damontecres.wholphin.data.model.mergeRepeated
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.ActivePlaybackRegistry
import com.github.damontecres.wholphin.services.BackdropService
import com.github.damontecres.wholphin.services.ExtrasService
import com.github.damontecres.wholphin.services.FavoriteWatchManager
import com.github.damontecres.wholphin.services.HomeFreshness
import com.github.damontecres.wholphin.services.MediaManagementService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PeopleFavorites
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.services.SavedHome
import com.github.damontecres.wholphin.services.SeerrService
import com.github.damontecres.wholphin.services.ServerReportService
import com.github.damontecres.wholphin.services.StreamChoiceService
import com.github.damontecres.wholphin.services.ThemeSongPlayer
import com.github.damontecres.wholphin.services.TrailerService
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.services.deleteItem
import com.github.damontecres.wholphin.ui.ItemRowFields
import com.github.damontecres.wholphin.ui.components.isKidOrUnknown
import com.github.damontecres.wholphin.ui.detail.KidEpisodeSource
import com.github.damontecres.wholphin.ui.detail.KidPlay
import com.github.damontecres.wholphin.ui.detail.KidSeriesPlay
import com.github.damontecres.wholphin.ui.detail.KidTitlePage
import com.github.damontecres.wholphin.ui.detail.movie.MovieDetailsMemory
import com.github.damontecres.wholphin.ui.detail.movie.SeriesDetailsMemory
import com.github.damontecres.wholphin.ui.equalsNotNull
import com.github.damontecres.wholphin.ui.gt
import com.github.damontecres.wholphin.ui.launchDefault
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.letNotEmpty
import com.github.damontecres.wholphin.ui.lt
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.showToast
import com.github.damontecres.wholphin.util.ApiRequestPager
import com.github.damontecres.wholphin.util.BlockingList
import com.github.damontecres.wholphin.util.DataLoadingState
import com.github.damontecres.wholphin.util.ExceptionHandler
import com.github.damontecres.wholphin.util.GetEpisodesRequestHandler
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.successValue
import com.google.common.cache.CacheBuilder
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.tvShowsApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.request.GetEpisodesRequest
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.jellyfin.sdk.model.api.request.GetSimilarItemsRequest
import timber.log.Timber
import java.util.UUID

/** How long focus rests on an episode before its cast is asked for, in milliseconds */
private const val EPISODE_CAST_WAIT = 200L

/** Smaller page size for season episodes (75% smaller MEDIA_SOURCES JSON payload on large seasons). */
private const val EPISODE_PAGE_SIZE = 25

/** Episode pages kept, so going back along a long season doesn't load it again (800 episodes) */
private const val EPISODE_PAGES_KEPT = 32L

/** A page of episodes is asked for when focus is this close to it, so a held LEFT or RIGHT doesn't meet empty cards */
private const val EPISODE_READ_AHEAD = 20

/** Coming back to a page reads its list again after this long even if nothing changed here: another device may have */
private const val RETURN_REFRESH_MS = 30_000L

@HiltViewModel(assistedFactory = SeriesViewModel.Factory::class)
class SeriesViewModel
    @AssistedInject
    constructor(
        private val api: ApiClient,
        @param:ApplicationContext val context: Context,
        val serverRepository: ServerRepository,
        private val navigationManager: NavigationManager,
        private val itemPlaybackRepository: ItemPlaybackRepository,
        private val playbackLanguageChoiceDao: PlaybackLanguageChoiceDao,
        private val seriesMemory: SeriesDetailsMemory,
        private val themeSongPlayer: ThemeSongPlayer,
        private val favoriteWatchManager: FavoriteWatchManager,
        private val peopleFavorites: PeopleFavorites,
        private val trailerService: TrailerService,
        private val extrasService: ExtrasService,
        val streamChoiceService: StreamChoiceService,
        val serverReportService: ServerReportService,
        private val userPreferencesService: UserPreferencesService,
        private val backdropService: BackdropService,
        private val seerrService: SeerrService,
        private val mediaManagementService: MediaManagementService,
        private val activePlaybackRegistry: ActivePlaybackRegistry,
        @Assisted val seriesId: UUID,
        @Assisted val seasonEpisodeIds: SeasonEpisodeIds?,
        @Assisted val seriesPageType: SeriesPageType,
    ) : ViewModel() {
        @AssistedFactory
        interface Factory {
            fun create(
                seriesId: UUID,
                seasonEpisodeIds: SeasonEpisodeIds?,
                seriesPageType: SeriesPageType,
            ): SeriesViewModel
        }

        private val _state = MutableStateFlow(SeriesState())
        val state: StateFlow<SeriesState> = _state

        val position = MutableStateFlow(SeriesOverviewPosition(0, 0))

        private val epoch = serverRepository.sessionEpoch.value
        private val owner = serverRepository.currentUser
        internal val sessionEpoch: Long get() = epoch
        internal val ownerId: UUID? get() = owner?.id

        /** The kid title page (owner mockup 2026-10-23) for a kid or unknown session (fail closed); adults keep theirs */
        val kidPage: Boolean = isKidOrUnknown(owner)

        val currentSession: Boolean
            get() {
                if (epoch != serverRepository.sessionEpoch.value || owner == null) return false
                val user = serverRepository.currentUser ?: return false
                return owner.id == user.id && owner.serverId == user.serverId && owner.rowId == user.rowId &&
                    owner.policyState == user.policyState && owner.maxParentalRating == user.maxParentalRating
            }

        private val fast = PerfFeatures.navigation
        private var verifyJob: Job? = null
        private var pendingAction: Job? = null
        private var cachedPlc: PlaybackLanguageChoice? = null

        /** The [TrackChoiceFreshness] mark [cachedPlc] was read at: the player saves choices too, behind this page */
        private var cachedPlcMark = -1L
        private var openedOnce = false

        /** When a list on the page was read: the [HomeFreshness] mark and the time then */
        private data class ListRead(
            val changes: Long,
            val at: Long,
        )

        /** Wall clock, as the time since boot may stop while the TV sleeps */
        internal var now: () -> Long = System::currentTimeMillis

        @Volatile private var seasonsRead: ListRead? = null

        @Volatile private var episodesRead: ListRead? = null
        private var seasonsRefresh: Job? = null
        private var episodesRefresh: Job? = null

        private fun listRead() = ListRead(HomeFreshness.mark(), now())

        /** Nothing changed on this device since the list was read, and that was moments ago */
        private fun ListRead.isRecent() = changes == HomeFreshness.mark() && now() - at in 0 until RETURN_REFRESH_MS

        private val memoryKey: MovieDetailsMemory.Key?
            get() {
                if (!fast || kidPage || owner == null || !currentSession) return null
                val dto = serverRepository.currentUserDto?.takeIf { it.id == owner.id } ?: return null
                val policy = dto.policy?.takeIf { SavedHome.permitsSnapshot(it) } ?: return null
                return MovieDetailsMemory.Key.of(owner, epoch, seriesId, policy)
            }

        private fun openingSeriesPreview(key: MovieDetailsMemory.Key?): BaseItem? {
            if (!fast || kidPage || owner == null || !currentSession || key == null) return null
            return when (val dest = navigationManager.backStack.lastOrNull()) {
                is Destination.MediaItem -> {
                    if (seriesPageType != SeriesPageType.DETAILS) return null
                    val card = dest.openingCard ?: return null
                    if (card.id != seriesId || card.type != BaseItemKind.SERIES) return null
                    if (dest.openingEpoch != -1L && dest.openingEpoch != epoch) return null
                    if (dest.openingUserId != null && dest.openingUserId != owner.id) return null
                    card
                }

                is Destination.SeriesOverview -> {
                    if (seriesPageType != SeriesPageType.OVERVIEW) return null
                    if (dest.itemId != seriesId) return null
                    if (dest.openingEpoch != -1L && dest.openingEpoch != epoch) return null
                    if (dest.openingUserId != null && dest.openingUserId != owner.id) return null
                    dest.openingSeries?.takeIf { it.id == seriesId }
                        ?: dest.openingCard?.let { card ->
                            when {
                                card.id == seriesId && card.type == BaseItemKind.SERIES -> {
                                    card
                                }

                                card.data.seriesId == seriesId -> {
                                    BaseItem(
                                        org.jellyfin.sdk.model.api.BaseItemDto(
                                            id = seriesId,
                                            type = BaseItemKind.SERIES,
                                            name = card.data.seriesName ?: card.name,
                                            overview = card.data.overview,
                                            officialRating = card.data.officialRating,
                                            productionYear = card.data.productionYear,
                                            communityRating = card.data.communityRating,
                                            genres = card.data.genres,
                                            studios = card.data.studios,
                                            imageTags =
                                                card.data.seriesPrimaryImageTag?.let { tag ->
                                                    mapOf(org.jellyfin.sdk.model.api.ImageType.PRIMARY to tag)
                                                },
                                            backdropImageTags = card.data.parentBackdropImageTags,
                                        ),
                                        useSeriesForPrimary = true,
                                    )
                                }

                                else -> {
                                    null
                                }
                            }
                        }
                }

                else -> {
                    null
                }
            }
        }

        private suspend fun requireSession() {
            currentCoroutineContext().ensureActive()
            if (!currentSession) throw CancellationException("Series session changed")
        }

        private fun stillOnSeries(): Boolean =
            when (val top = navigationManager.backStack.lastOrNull()) {
                is Destination.MediaItem -> seriesPageType == SeriesPageType.DETAILS && top.itemId == seriesId
                is Destination.SeriesOverview -> seriesPageType == SeriesPageType.OVERVIEW && top.itemId == seriesId
                else -> false
            }

        /** The kid page's Play button, found after the page shows (review round 2) */
        private val kidSeriesPlay: KidSeriesPlay? =
            if (kidPage && seriesPageType == SeriesPageType.DETAILS) {
                KidSeriesPlay(
                    scope = viewModelScope,
                    source =
                        object : KidEpisodeSource {
                            override suspend fun nextUp() =
                                api.tvShowsApi
                                    .getNextUp(seriesId = seriesId)
                                    .content.items

                            override suspend fun episodes(
                                startIndex: Int,
                                limit: Int,
                            ): KidTitlePage.EpisodePage {
                                val page =
                                    api.tvShowsApi
                                        .getEpisodes(seriesId, startIndex = startIndex, limit = limit, enableImages = false)
                                        .content
                                return KidTitlePage.EpisodePage(page.items, page.totalRecordCount)
                            }
                        },
                    publish = { play -> _state.update { it.copy(kidPlay = play) } },
                    context = WholphinDispatchers.IO,
                )
            } else {
                null
            }

        init {
            addCloseable { themeSongPlayer.stop(owner = this) }
            if (fast) seriesMemory.retainEpoch(epoch)
            viewModelScope.launch {
                serverRepository.sessionEpoch.first { it != epoch }
                verifyJob?.cancel()
                pendingAction?.cancel()
                chosenStreamsJob?.cancel()
                peopleInEpisodeJob?.cancel()
                _state.value = SeriesState()
            }

            val token = PerfTrace.token()
            val changes = HomeFreshness.mark()
            val started = seriesMemory.nanoTime()
            val key = memoryKey
            val remembered = key?.let { seriesMemory.get(it, changes) }
            val preview = remembered?.series ?: openingSeriesPreview(key)
            if (preview != null && currentSession) {
                _state.value = SeriesState(series = DataLoadingState.Success(preview), verified = false)
                PerfTrace.stage(if (remembered != null) "series_remembered" else "series_opening_preview", token)
            }

            verifyJob =
                viewModelScope.launchIO {
                    Timber.v("Start")
                    requireSession()
                    // Speed plan step 7 (2026-11): the seasons need only the show's id, so for adults they are asked for
                    // together with the show instead of after it. A kid page keeps the old order: the kid content rules
                    // look the show up themselves when its seasons are asked for first, which would add a request
                    val early = if (kidPage) null else startSeasonsAndEpisodes()
                    val plcMark = TrackChoiceFreshness.mark()
                    val plcDeferred =
                        if (seriesPageType == SeriesPageType.OVERVIEW && owner != null) {
                            async(WholphinDispatchers.IO) {
                                runCatching { playbackLanguageChoiceDao.get(owner.rowId, seriesId) }
                            }
                        } else {
                            null
                        }
                    val openingSeasonSpecials =
                        (navigationManager.backStack.lastOrNull() as? Destination.SeriesOverview)
                            ?.takeIf {
                                !kidPage &&
                                    it.itemId == seriesId &&
                                    (it.openingEpoch == -1L || it.openingEpoch == epoch) &&
                                    (it.openingUserId == null || it.openingUserId == owner?.id)
                            }?.openingCard
                            ?.takeIf { it.id == seasonEpisodeIds?.seasonId }
                            ?.data
                            ?.specialFeatureCount
                    val earlySeasonExtras: Deferred<List<ExtrasItem>>? =
                        if (!kidPage && seriesPageType == SeriesPageType.OVERVIEW && seasonEpisodeIds != null &&
                            (openingSeasonSpecials ?: 1) > 0
                        ) {
                            async(WholphinDispatchers.IO) {
                                runCatching { extrasService.getExtras(seasonEpisodeIds.seasonId) }.getOrDefault(emptyList())
                            }
                        } else {
                            null
                        }
                    val series =
                        try {
                            PerfTrace.stage("series_fetch_start", token)
                            val dto = api.userLibraryApi.getItem(seriesId).content
                            requireSession()
                            check(dto.id == seriesId) { "Unexpected series response" }
                            PerfTrace.stage("series_fetched", token)
                            BaseItem(dto)
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            Timber.e(ex, "Error fetching series %s", seriesId)
                            early?.first?.cancel()
                            early?.second?.cancel()
                            plcDeferred?.cancel()
                            earlySeasonExtras?.cancel()
                            key?.let(seriesMemory::forget)
                            if (currentSession) {
                                _state.update { it.copy(series = DataLoadingState.Error(ex), verified = false) }
                            }
                            return@launchIO
                        }
                    requireSession()
                    val restoredRows =
                        remembered?.rows?.takeIf {
                            seriesPageType == SeriesPageType.DETAILS &&
                                it.series == series &&
                                HomeFreshness.mark() == changes &&
                                key == memoryKey
                        }
                    if (!fast || !kidPage) {
                        viewModelScope.launchDefault {
                            mediaManagementService.collectCanDelete(flowOf(series)) { canDelete ->
                                _state.update { if (currentSession) it.copy(canDeleteSeries = canDelete) else it }
                            }
                        }
                    }
                    key?.let { seriesMemory.verified(it, series, MovieDetailsMemory.Stamp(changes, started)) }

                    val remoteTrailers = if (!kidPage) trailerService.getRemoteTrailers(series) else emptyList()
                    var optionalJob: Deferred<Boolean>? = null
                    if (seriesPageType == SeriesPageType.DETAILS) {
                        if (restoredRows != null) {
                            if (restoredRows.seasons != null) early?.first?.cancel()
                            _state.update {
                                val shownItem = it.series.successValue?.takeIf { shown -> fast && shown == series }
                                val display = shownItem ?: series
                                it.copy(
                                    series = DataLoadingState.Success(display),
                                    seasons = restoredRows.seasons ?: it.seasons,
                                    trailers = restoredRows.trailers,
                                    people = restoredRows.people,
                                    extras = restoredRows.extras,
                                    similar = restoredRows.similar,
                                    discovered = restoredRows.discovered,
                                    verified = true,
                                )
                            }
                            PerfTrace.stage("series_rows_restored", token)
                        } else {
                            if (!kidPage) {
                                _state.update {
                                    val shownItem = it.series.successValue?.takeIf { shown -> fast && shown == series }
                                    val display = shownItem ?: series
                                    it.copy(
                                        series = DataLoadingState.Success(display),
                                        trailers = remoteTrailers,
                                        verified = true,
                                    )
                                }
                            }
                            // Run optional DETAILS rows in parallel right now instead of waiting for seasons!
                            optionalJob = startDetailsOptionalRows(series, remoteTrailers)
                        }
                    } else if (!kidPage) {
                        _state.update {
                            val shownItem = it.series.successValue?.takeIf { shown -> fast && shown == series }
                            val display = shownItem ?: series
                            it.copy(series = DataLoadingState.Success(display), verified = true)
                        }
                    }

                    plcDeferred?.await()?.onSuccess {
                        cachedPlc = it
                        cachedPlcMark = plcMark
                    }

                    val seasons: List<BaseItem?>
                    val episodes: EpisodeList
                    if (restoredRows?.seasons != null && seriesPageType == SeriesPageType.DETAILS) {
                        seasons = restoredRows.seasons
                        episodes = EpisodeList.Loading
                    } else {
                        val (seasonsDeferred, episodeListDeferred) = early ?: startSeasonsAndEpisodes()
                        val pair =
                            try {
                                val loadedSeasons = seasonsDeferred.await()
                                val loadedEpisodes =
                                    try {
                                        episodeListDeferred.await()
                                    } catch (ex: CancellationException) {
                                        throw ex
                                    } catch (ex: Exception) {
                                        if (kidPage) throw ex
                                        EpisodeList.Error(ex)
                                    }
                                loadedSeasons to loadedEpisodes
                            } catch (ex: CancellationException) {
                                throw ex
                            } catch (ex: Exception) {
                                Timber.e(ex, "Exception fetching seasons/episodes for series %s", seriesId)
                                earlySeasonExtras?.cancel()
                                if (currentSession) {
                                    _state.update { it.copy(series = DataLoadingState.Error(ex), verified = false) }
                                }
                                return@launchIO
                            }
                        seasons = pair.first
                        episodes = pair.second
                    }
                    requireSession()
                    Timber.v("Done")

                    // Compute seasonTabIndex BEFORE emitting state so SeriesOverview binds the right season once (no 2nd rebind)
                    val initialSeasonIndex =
                        if (seriesPageType == SeriesPageType.OVERVIEW && seasonEpisodeIds != null) {
                            (seasons as? ApiRequestPager<*>)
                                ?.let {
                                    findIndexByNumberOrIdFast(
                                        targetNum = seasonEpisodeIds.seasonNumber,
                                        targetId = seasonEpisodeIds.seasonId,
                                        list = it,
                                        parentId = null,
                                        parentIndex = null,
                                    )
                                }?.coerceAtLeast(0) ?: 0
                        } else {
                            0
                        }
                    val initialEpisodeIndex = (episodes as? EpisodeList.Success)?.initialEpisodeIndex ?: 0
                    if (seriesPageType == SeriesPageType.OVERVIEW) {
                        position.value =
                            SeriesOverviewPosition(
                                seasonTabIndex = initialSeasonIndex,
                                episodeRowIndex = initialEpisodeIndex,
                            )
                    }
                    _state.update {
                        val shownItem = it.series.successValue?.takeIf { shown -> fast && shown == series }
                        val display = shownItem ?: series
                        it.copy(
                            series = DataLoadingState.Success(display),
                            seasons = seasons,
                            episodes = episodes,
                            trailers = if (it.trailers.isEmpty()) remoteTrailers else it.trailers,
                            verified = true,
                        )
                    }
                    if (restoredRows?.seasons != null) {
                        val age = (started - restoredRows.stamp.startedNanos) / 1_000_000L
                        seasonsRead = ListRead(changes, now() - age)
                    }
                    PerfTrace.stage("series_ready", token)
                    // Defer heavy 1080p backdrop fetch + Palette decode until after series + seasons are ready
                    // so it never contends with live verification HTTP/2 or first-frame layout.
                    viewModelScope.launchIO {
                        requireSession()
                        backdropService.submit(series, pauseFirst = false)
                    }
                    // The kid page's Play button follows the page (review round 2)
                    kidSeriesPlay?.open()

                    if (earlySeasonExtras != null) {
                        viewModelScope.launchIO {
                            val extras = earlySeasonExtras.await()
                            if (currentSession) _state.update { it.copy(extras = extras) }
                        }
                    }

                    if (optionalJob != null && fast && !kidPage && key != null) {
                        viewModelScope.launchIO {
                            if (!optionalJob.await() || !currentSession) return@launchIO
                            val s = state.value
                            val currentSeries = s.series.successValue ?: return@launchIO
                            if (!s.verified || currentSeries != series) return@launchIO
                            val cachedSeasons =
                                if (seasons.size in 1..20) {
                                    seasons.indices.mapNotNull { seasons.getOrNull(it) }.takeIf { it.size == seasons.size }
                                } else {
                                    null
                                }
                            seriesMemory.rowsLoaded(
                                key,
                                SeriesDetailsMemory.Rows(
                                    series = currentSeries,
                                    seasons = cachedSeasons,
                                    trailers = s.trailers,
                                    people = s.people,
                                    extras = s.extras,
                                    similar = s.similar,
                                    discovered = s.discovered,
                                    stamp = MovieDetailsMemory.Stamp(changes, started),
                                ),
                            )
                        }
                    }

                    mediaManagementService.deletedItemFlow
                        .onEach { deletedItem ->
                            if (deletedItem.item.data.seriesId == seriesId && currentSession) {
                                Timber.d(
                                    "Item %s deleted from series %s",
                                    deletedItem.item.id,
                                    seriesId,
                                )
                                val refreshedSeasons = getSeasons(seasonEpisodeIds?.seasonNumber).await()
                                _state.update { it.copy(seasons = refreshedSeasons) }
                            }
                        }.catch { ex ->
                            Timber.e(ex, "Error refreshing after deleted item")
                        }.launchIn(viewModelScope)
                }
        }

        private fun startDetailsOptionalRows(
            series: BaseItem,
            remoteTrailers: List<Trailer>,
        ): Deferred<Boolean> =
            viewModelScope.async {
                supervisorScope {
                    val jobs = mutableListOf<Job>()
                    var ok = true
                    if (!kidPage) {
                        jobs +=
                            launchIO {
                                try {
                                    requireSession()
                                    trailerService.getLocalTrailers(series).letNotEmpty { localTrailers ->
                                        _state.update { if (currentSession) it.copy(trailers = localTrailers + remoteTrailers) else it }
                                    }
                                } catch (ex: CancellationException) {
                                    ok = false
                                    throw ex
                                } catch (ex: Exception) {
                                    ok = false
                                    Timber.w(ex, "Error loading local trailers for series %s", seriesId)
                                }
                            }
                        jobs +=
                            launchIO {
                                try {
                                    requireSession()
                                    val people = peopleFavorites.getPeopleFor(series)
                                    _state.update { if (currentSession) it.copy(people = people) else it }
                                } catch (ex: CancellationException) {
                                    ok = false
                                    throw ex
                                } catch (ex: Exception) {
                                    ok = false
                                    Timber.w(ex, "Error loading cast for series %s", seriesId)
                                }
                            }
                        if ((series.data.specialFeatureCount ?: 1) > 0) {
                            jobs +=
                                launchIO {
                                    try {
                                        requireSession()
                                        val extras = extrasService.getExtras(series.id)
                                        _state.update { if (currentSession) it.copy(extras = extras) else it }
                                    } catch (ex: CancellationException) {
                                        ok = false
                                        throw ex
                                    } catch (ex: Exception) {
                                        ok = false
                                        Timber.w(ex, "Error loading extras for series %s", seriesId)
                                    }
                                }
                        }
                        // WeaselPlex has no Requests row on series pages
                        if (BuildConfig.FLAVOR != "weaselfin") {
                            jobs +=
                                launchIO {
                                    try {
                                        requireSession()
                                        val results = seerrService.similar(series).orEmpty()
                                        _state.update { if (currentSession) it.copy(discovered = results) else it }
                                    } catch (ex: CancellationException) {
                                        ok = false
                                        throw ex
                                    } catch (ex: Exception) {
                                        ok = false
                                        Timber.w(ex, "Error loading Seerr similar for series %s", seriesId)
                                    }
                                }
                        }
                    }
                    if (state.value.similar.isEmpty()) {
                        jobs +=
                            launchIO {
                                try {
                                    requireSession()
                                    val similar =
                                        api.libraryApi
                                            .getSimilarItems(
                                                GetSimilarItemsRequest(
                                                    userId = owner?.id,
                                                    itemId = seriesId,
                                                    fields = ItemRowFields,
                                                    limit = 25,
                                                ),
                                            ).content.items
                                            .map { BaseItem(it, true) }
                                    _state.update { if (currentSession) it.copy(similar = similar) else it }
                                } catch (ex: CancellationException) {
                                    ok = false
                                    throw ex
                                } catch (ex: Exception) {
                                    ok = false
                                    Timber.w(ex, "Error loading similar series for %s", seriesId)
                                }
                            }
                    }
                    jobs.joinAll()
                    ok && jobs.none { it.isCancelled }
                }
            }

        /** Wait for live series verification before running playback or edit actions from an adult preview. */
        fun whenVerified(action: (BaseItem) -> Unit) {
            if (!currentSession || !stillOnSeries()) return
            pendingAction?.cancel()
            pendingAction = null
            val current = state.value
            if (!fast || current.verified) {
                current.series.successValue
                    ?.takeIf { it.id == seriesId }
                    ?.let(action)
                return
            }
            pendingAction =
                viewModelScope.launch {
                    verifyJob?.join()
                    if (!currentSession || !stillOnSeries()) return@launch
                    val s = state.value
                    val item = s.series.successValue?.takeIf { s.verified && it.id == seriesId } ?: return@launch
                    pendingAction = null
                    action(item)
                }
        }

        fun cancelPendingActions() {
            pendingAction?.cancel()
            pendingAction = null
        }

        fun onResumePage() {
            val s = state.value
            val item = s.series.successValue ?: return
            if (!currentSession || !s.verified) return
            // Back from watching, the next episode has moved on; not on the first display, which [open] covers
            kidSeriesPlay?.resumed()
            viewModelScope.launchDefault { backdropService.submit(item, pauseFirst = false) }
            viewModelScope.launchDefault {
                themeSongPlayer.playThemeFor(seriesId, owner = this@SeriesViewModel)
            }
        }

        /** The episode that had last started playing when the page went behind another one */
        private var episodeWhenLeft: ActivePlaybackRegistry.PlayedEpisode? = null

        /** The page is going behind another page (the player, a person, ...) */
        fun onLeavePage() {
            episodeWhenLeft = activePlaybackRegistry.lastEpisode.value
        }

        /**
         * Back on the page: the season's episodes are read again (watched marks, progress) when something changed or
         * after a while ([refreshEpisodes]). If an episode of this series started playing meanwhile, as when the player's
         * queue moves on, that episode is selected instead, in its own season.
         */
        fun onBackFromPage(seasonTabIndex: Int) {
            val seasons = state.value.seasons
            val played =
                activePlaybackRegistry.lastEpisode.value?.takeIf { it !== episodeWhenLeft && it.seriesId == seriesId }
            val playedSeasonId = played?.seasonId
            if (played == null || playedSeasonId == null) {
                if (fast && !kidPage && state.value.episodes is EpisodeList.Success) {
                    refreshEpisodes()
                    return
                }
                seasons.getOrNull(seasonTabIndex)?.let { loadEpisodes(it.id, it.indexNumber) }
                return
            }
            viewModelScope.launchIO(ExceptionHandler(true)) {
                val seasonIndex =
                    (seasons as? ApiRequestPager<*>)?.let {
                        findIndexByNumberOrIdFast(
                            targetNum = played.seasonNumber,
                            targetId = playedSeasonId,
                            list = it,
                            parentId = null,
                            parentIndex = null,
                        )
                    } ?: seasons.indexOfFirst { it?.id == playedSeasonId }
                if (seasonIndex < 0) {
                    // Not one of the page's seasons
                    withContext(WholphinDispatchers.Main) {
                        seasons.getOrNull(seasonTabIndex)?.let { loadEpisodes(it.id, it.indexNumber) }
                    }
                    return@launchIO
                }
                val episodes =
                    try {
                        loadEpisodesInternal(playedSeasonId, played.seasonNumber, played.itemId, played.episodeNumber)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.e(ex, "Error loading episodes for $seriesId for season $playedSeasonId")
                        EpisodeList.Error(ex)
                    }
                val newSeason = (state.value.episodes as? EpisodeList.Success)?.seasonId != playedSeasonId
                // Together on the main thread, so the page sees the new position with the new episodes: the episode row
                // scrolls to the position it has when the list arrives
                withContext(WholphinDispatchers.Main) {
                    position.value =
                        SeriesOverviewPosition(seasonIndex, (episodes as? EpisodeList.Success)?.initialEpisodeIndex ?: 0)
                    _state.update {
                        if (newSeason) {
                            it.copy(episodes = episodes, peopleInEpisode = PeopleInItem(), extras = emptyList())
                        } else {
                            it.copy(episodes = episodes)
                        }
                    }
                }
                if (newSeason && !kidPage) {
                    val extras = extrasService.getExtras(playedSeasonId)
                    _state.update { it.copy(extras = extras) }
                }
            }
        }

        fun refresh() {
            if (!openedOnce) {
                openedOnce = true
                return
            }
            if (fast && !kidPage) {
                // Not read yet: the page is still opening
                val read = seasonsRead ?: return
                if (read.isRecent()) return
            }
            refreshSeasons()
        }

        /** Read the seasons again behind the ones shown (their watched and favorite badges), without moving focus */
        private fun refreshSeasons() {
            if (state.value.series.successValue == null) return
            seasonsRefresh?.cancel()
            seasonsRefresh =
                viewModelScope.launchIO {
                    val read = listRead()
                    val currentSeasons = state.value.seasons
                    if (currentSeasons is ApiRequestPager<*>) {
                        if (kidPage) currentSeasons.refresh(allPages = true) else currentSeasons.refreshLoaded()
                        seasonsRead = read
                    } else {
                        val freshSeasons = getSeasons(null).await()
                        _state.update { if (currentSession) it.copy(seasons = freshSeasons) else it }
                    }
                }
        }

        /**
         * Read the season's episodes again behind the ones shown, without moving focus, if something changed since they
         * were read or a while has passed (progress made on another device). Adults only: a kid's page loads them anew.
         */
        fun refreshEpisodes() {
            if (!fast || kidPage || !currentSession || episodesRefresh?.isActive == true) return
            val shown = state.value.episodes as? EpisodeList.Success ?: return
            val last = episodesRead ?: return
            if (last.isRecent()) return
            if (last.changes != HomeFreshness.mark()) loadSeasonExtras(shown.seasonId)
            episodesRefresh =
                viewModelScope.launchIO {
                    val read = listRead()
                    shown.episodes.refreshLoaded()
                    // Not if another season was opened meanwhile
                    if (state.value.episodes === shown) episodesRead = read
                }
        }

        fun release() {
            themeSongPlayer.stop(owner = this)
        }

        /**
         * Start the seasons request and, on the season page, the episodes: of the season the page was opened on, or
         * else of the first season once the seasons are known.
         */
        private fun startSeasonsAndEpisodes(): Pair<Deferred<List<BaseItem?>>, Deferred<EpisodeList>> {
            val seasonsDeferred = getSeasons(seasonEpisodeIds?.seasonNumber)
            val episodeListDeferred =
                if (seriesPageType == SeriesPageType.OVERVIEW) {
                    viewModelScope.async(WholphinDispatchers.IO) {
                        if (seasonEpisodeIds != null) {
                            loadEpisodesInternal(
                                seasonEpisodeIds.seasonId,
                                seasonEpisodeIds.seasonNumber,
                                seasonEpisodeIds.episodeId,
                                seasonEpisodeIds.episodeNumber,
                            )
                        } else {
                            seasonsDeferred.await().firstOrNull()?.let {
                                loadEpisodesInternal(
                                    it.id,
                                    it.indexNumber,
                                    null,
                                    null,
                                )
                            } ?: EpisodeList.Error(message = "Could not determine season")
                        }
                    }
                } else {
                    CompletableDeferred(value = EpisodeList.Loading)
                }
            return seasonsDeferred to episodeListDeferred
        }

        private fun getSeasons(seasonNum: Int?): Deferred<List<BaseItem?>> =
            viewModelScope.async(WholphinDispatchers.IO) {
                Timber.v("getSeasons for %s", seriesId)
                val read = listRead()
                val request =
                    GetItemsRequest(
                        parentId = seriesId,
                        recursive = false,
                        includeItemTypes = listOf(BaseItemKind.SEASON),
                        sortBy = listOf(ItemSortBy.INDEX_NUMBER),
                        sortOrder = listOf(SortOrder.ASCENDING),
                        enableUserData = seriesPageType == SeriesPageType.DETAILS,
                        fields =
                            if (seriesPageType == SeriesPageType.DETAILS) {
                                listOf(
                                    ItemFields.PRIMARY_IMAGE_ASPECT_RATIO,
                                    ItemFields.CAN_DELETE,
                                    ItemFields.SPECIAL_FEATURE_COUNT,
                                )
                            } else {
                                listOf(
                                    ItemFields.CAN_DELETE,
                                    ItemFields.SPECIAL_FEATURE_COUNT,
                                )
                            },
                    )
                val pager =
                    ApiRequestPager(
                        api,
                        request,
                        GetItemsRequestHandler,
                        viewModelScope,
                        pageSize = 20,
                    ).init(seasonNum ?: 0)
                seasonsRead = read
                pager
            }

        private suspend fun loadEpisodesInternal(
            seasonId: UUID,
            seasonNum: Int?,
            episodeId: UUID?,
            episodeNumber: Int?,
            startIndex: Int = 0,
        ): EpisodeList {
            val read = listRead()
            val request =
                GetEpisodesRequest(
                    seriesId = seriesId,
                    seasonId = seasonId,
                    sortBy = ItemSortBy.INDEX_NUMBER,
                    fields =
                        listOf(
                            ItemFields.MEDIA_SOURCES,
                            ItemFields.MEDIA_SOURCE_COUNT,
                            ItemFields.OVERVIEW,
                            ItemFields.CUSTOM_RATING,
                            ItemFields.PRIMARY_IMAGE_ASPECT_RATIO,
                            ItemFields.CAN_DELETE,
                            ItemFields.PARENT_ID,
                        ),
                )
            Timber.v(
                "loadEpisodesInternal: episodeId=%s, episodeNumber=%s",
                episodeId,
                episodeNumber,
            )
            val pager =
                ApiRequestPager(
                    api,
                    request,
                    GetEpisodesRequestHandler,
                    viewModelScope,
                    pageSize = EPISODE_PAGE_SIZE,
                    cacheSize = EPISODE_PAGES_KEPT,
                )
            // The kid content rules can shorten any page, moving the episodes after it: a kid's page needs all the earlier ones
            pager.init(if (kidPage) 0 else (episodeNumber?.minus(1) ?: startIndex).coerceAtLeast(0))
            val initialIndex =
                if (kidPage) {
                    kidEpisodeIndex(pager, episodeId, episodeNumber, seasonId, seasonNum, startIndex)
                } else if (episodeId != null || episodeNumber != null) {
                    findEpisodeIndex(pager, request, episodeId, episodeNumber, seasonId, seasonNum)
                } else if (pager.isNotEmpty()) {
                    // Force the page to be fetched
                    startIndex.coerceIn(0, pager.lastIndex).also { pager.getBlocking(it) }
                } else {
                    0
                }
            Timber.v("Loaded ${pager.size} episodes for season $seasonId, initialIndex=$initialIndex")
            episodesRead = read
            return EpisodeList.Success(seasonId, pager, initialIndex)
        }

        /** An episode's position once every page before it has loaded, so that it doesn't move afterwards */
        private suspend fun kidEpisodeIndex(
            pager: ApiRequestPager<GetEpisodesRequest>,
            episodeId: UUID?,
            episodeNumber: Int?,
            seasonId: UUID,
            seasonNum: Int?,
            startIndex: Int,
        ): Int {
            if (episodeId != null || episodeNumber != null) {
                val index = if (episodeId != null) pager.indexOfBlocking { it?.id == episodeId } else -1
                if (index >= 0) return index
                return pager
                    .indexOfBlocking { checkNumberOrId(episodeNumber, null, it) && checkParent(seasonId, seasonNum, it) }
                    .coerceAtLeast(0)
            }
            var index = 0
            while (index < pager.size) {
                pager.getBlocking(index)
                if (index == startIndex) break
                index++
            }
            return startIndex.coerceIn(0, pager.lastIndex.coerceAtLeast(0))
        }

        /**
         * Where an episode is in the season's [pager]. Its number is often not its position (numbers that run on through
         * the series, missing episodes), and searching a long season page by page would load every episode's media
         * details. So when the page loaded for its number doesn't hold it, the season's ids and numbers are asked for once.
         */
        private suspend fun findEpisodeIndex(
            pager: ApiRequestPager<GetEpisodesRequest>,
            request: GetEpisodesRequest,
            episodeId: UUID?,
            episodeNumber: Int?,
            seasonId: UUID,
            seasonNum: Int?,
        ): Int {
            if (pager.size > pager.pageSize) {
                val loaded =
                    pager.loadedIndexOf {
                        it.id == episodeId ||
                            (episodeId == null && it.indexNumber == episodeNumber && checkParent(seasonId, seasonNum, it))
                    }
                if (loaded >= 0) return loaded
                val episodes =
                    try {
                        api.tvShowsApi
                            .getEpisodes(
                                request.copy(
                                    fields = listOf(ItemFields.PARENT_ID),
                                    enableImages = false,
                                    enableUserData = false,
                                ),
                            ).content.items
                            .map { BaseItem(it) }
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.w(ex, "Couldn't list the episodes of season %s", seasonId)
                        emptyList()
                    }
                if (episodes.isNotEmpty()) {
                    val index =
                        findIndexByNumberOrId(episodeNumber, episodeId, BlockingList.of<BaseItem?>(episodes), seasonId, seasonNum)
                    // The kid content rules may have left the pager with other positions: then it is searched as before
                    if (index in pager.indices && pager.getBlocking(index)?.id == episodes[index].id) return index
                }
            }
            return findIndexByNumberOrIdFast(
                targetNum = episodeNumber,
                targetId = episodeId,
                list = pager,
                parentId = seasonId,
                parentIndex = seasonNum,
            ).coerceAtLeast(0)
        }

        /** Load the episodes on either side of [index] before they are scrolled to */
        fun readAhead(index: Int) {
            val pager = (state.value.episodes as? EpisodeList.Success)?.episodes ?: return
            // Reading a missing item loads its page
            pager.getOrNull(index + EPISODE_READ_AHEAD)
            pager.getOrNull(index - EPISODE_READ_AHEAD)
        }

        fun loadEpisodes(
            seasonId: UUID,
            seasonNum: Int?,
        ) {
            val currentEpisodes = (state.value.episodes as? EpisodeList.Success)
            if (currentEpisodes == null || currentEpisodes.seasonId != seasonId) {
                _state.update {
                    it.copy(
                        peopleInEpisode = PeopleInItem(),
                        episodes = EpisodeList.Loading,
                        extras = emptyList(),
                    )
                }
            }
            // The season shown keeps its position, so that part of it is what must be loaded
            val startIndex = if (currentEpisodes?.seasonId == seasonId) position.value.episodeRowIndex else 0
            viewModelScope.launchIO(ExceptionHandler(true)) {
                val episodes =
                    try {
                        loadEpisodesInternal(seasonId, seasonNum, null, null, startIndex)
                    } catch (e: Exception) {
                        Timber.e(e, "Error loading episodes for $seriesId for season $seasonId")
                        EpisodeList.Error(e)
                    }
                _state.update { it.copy(episodes = episodes) }
            }
            if (!kidPage) loadSeasonExtras(seasonId)
        }

        /**
         * The episodes of the season shown didn't load: ask for them again, on the episode the page was opened for if this
         * is its season.
         */
        fun retryEpisodes() {
            if (!currentSession || state.value.episodes !is EpisodeList.Error) return
            val seasonTabIndex = position.value.seasonTabIndex
            val season = state.value.seasons.getOrNull(seasonTabIndex) ?: return
            val opened = seasonEpisodeIds?.takeIf { it.seasonId == season.id }
            _state.update { it.copy(episodes = EpisodeList.Loading) }
            viewModelScope.launchIO(ExceptionHandler(true)) {
                val episodes =
                    try {
                        loadEpisodesInternal(season.id, season.indexNumber, opened?.episodeId, opened?.episodeNumber)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.e(ex, "Error loading episodes for $seriesId for season ${season.id}")
                        EpisodeList.Error(ex)
                    }
                // Together on the main thread, as in [onBackFromPage]
                withContext(WholphinDispatchers.Main) {
                    // Another season was chosen meanwhile
                    if (!currentSession || position.value.seasonTabIndex != seasonTabIndex) return@withContext
                    if (episodes is EpisodeList.Success) {
                        position.value = SeriesOverviewPosition(seasonTabIndex, episodes.initialEpisodeIndex)
                    }
                    _state.update { it.copy(episodes = episodes) }
                }
            }
            if (!kidPage) loadSeasonExtras(season.id)
        }

        private fun loadSeasonExtras(seasonId: UUID) {
            val season = state.value.seasons.firstOrNull { it?.id == seasonId }
            if ((season?.data?.specialFeatureCount ?: 1) > 0) {
                viewModelScope.launchIO {
                    val extras = extrasService.getExtras(seasonId)
                    _state.update { it.copy(extras = extras) }
                }
            } else if (state.value.extras.isNotEmpty()) {
                _state.update { it.copy(extras = emptyList()) }
            }
        }

        private fun isSeason(itemId: UUID): Boolean = state.value.seasons.any { it?.id == itemId }

        fun setWatched(
            itemId: UUID,
            played: Boolean,
            listIndex: Int?,
        ) = viewModelScope.launch(WholphinDispatchers.IO + ExceptionHandler()) {
            favoriteWatchManager.setWatched(itemId, played)
            if (listIndex != null) {
                refreshEpisode(itemId, listIndex)
            } else if (isSeason(itemId)) {
                refreshSeasons()
            }
        }

        private fun updateSeries() {
            viewModelScope.launchIO {
                try {
                    val series =
                        api.userLibraryApi
                            .getItem(seriesId)
                            .content
                            .let(::BaseItem)
                    _state.update { it.copy(series = DataLoadingState.Success(series)) }
                    viewModelScope.launchIO {
                        val people = peopleFavorites.getPeopleFor(series)
                        _state.update { it.copy(people = people) }
                    }
                    viewModelScope.launchIO {
                        val seasons = getSeasons(null).await()
                        _state.update { it.copy(seasons = seasons) }
                    }
                } catch (ex: Exception) {
                    Timber.e(ex, "Error updating series")
                    showToast(context, "Error updating series")
                }
            }
        }

        fun setFavorite(
            itemId: UUID,
            favorite: Boolean,
            listIndex: Int?,
        ) = viewModelScope.launch(ExceptionHandler() + WholphinDispatchers.IO) {
            if (fast) verifyJob?.join()
            if (!currentSession || (fast && !state.value.verified)) return@launch
            val data = favoriteWatchManager.setFavorite(itemId, favorite)
            if (listIndex != null) {
                refreshEpisode(itemId, listIndex)
            } else if (itemId == seriesId) {
                val current = state.value.series.successValue
                if (fast && !kidPage && current != null && data.itemId == seriesId) {
                    val updated = current.copy(data = current.data.copy(userData = data))
                    _state.update { it.copy(series = DataLoadingState.Success(updated)) }
                } else {
                    updateSeries()
                }
            } else if (fast && !kidPage && isSeason(itemId)) {
                refreshSeasons()
            } else {
                val current = state.value.series.successValue
                if (fast && !kidPage && current != null) {
                    val people = peopleFavorites.getPeopleFor(current)
                    _state.update { it.copy(people = people) }
                } else {
                    updateSeries()
                }
            }
        }

        fun setWatchedSeries(played: Boolean) =
            viewModelScope.launch(ExceptionHandler() + WholphinDispatchers.IO) {
                if (fast) verifyJob?.join()
                if (!currentSession || (fast && !state.value.verified)) return@launch
                val data = favoriteWatchManager.setWatched(seriesId, played)
                val current = state.value.series.successValue
                if (fast && !kidPage && current != null && data.itemId == seriesId) {
                    val updated = current.copy(data = current.data.copy(userData = data))
                    _state.update { it.copy(series = DataLoadingState.Success(updated)) }
                    val seasons = getSeasons(null).await()
                    _state.update { it.copy(seasons = seasons) }
                } else {
                    updateSeries()
                }
            }

        fun refreshEpisode(
            itemId: UUID,
            listIndex: Int,
        ) = viewModelScope.launch(ExceptionHandler() + WholphinDispatchers.IO) {
            val eps = state.value.episodes
            if (eps is EpisodeList.Success) {
                eps.episodes.refreshItem(listIndex, itemId)
                _state.update { it.copy(episodes = eps) }
            }
            // Kind of hack to ensure the backdrop is reloaded if needed
            state.value.series.successValue
                ?.let { backdropService.submit(it) }
        }

        /**
         * Play whichever episode is next up for series or else the first episode
         */
        fun playNextUp() {
            whenVerified {
                viewModelScope.launch(ExceptionHandler() + WholphinDispatchers.IO) {
                    val result by api.tvShowsApi.getNextUp(seriesId = seriesId)
                    val nextUp =
                        result.items.firstOrNull() ?: api.tvShowsApi
                            .getEpisodes(
                                seriesId,
                                limit = 1,
                            ).content.items
                            .firstOrNull()
                    if (nextUp != null) {
                        withContext(WholphinDispatchers.Main) {
                            navigateTo(Destination.Playback(BaseItem(nextUp)))
                        }
                    } else {
                        showToast(
                            context,
                            "Could not find an episode to play",
                            Toast.LENGTH_SHORT,
                        )
                    }
                }
            }
        }

        /** Open a random episode of the series. */
        fun onClickRandomEpisode() {
            whenVerified {
                viewModelScope.launchIO {
                    try {
                        val episode =
                            GetItemsRequestHandler
                                .execute(
                                    api,
                                    GetItemsRequest(
                                        userId = serverRepository.currentUser?.id,
                                        parentId = seriesId,
                                        recursive = true,
                                        includeItemTypes = listOf(BaseItemKind.EPISODE),
                                        sortBy = listOf(ItemSortBy.RANDOM),
                                        limit = 1,
                                        enableTotalRecordCount = false,
                                    ),
                                ).content.items
                                .firstOrNull()
                                ?.let { BaseItem(it, false) }
                        episode?.let { navigateTo(it.destination()) }
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.e(ex, "Error getting a random episode of %s", seriesId)
                    }
                }
            }
        }

        fun navigateTo(destination: Destination) {
            cancelPendingActions()
            if (!currentSession) return
            release()
            navigationManager.navigateTo(destination)
        }

        private var chosenStreamsJob: Job? = null

        /** The series' saved languages, read again once any track choice was saved or cleared (in the player, say) */
        private suspend fun languageChoice(item: BaseItem): PlaybackLanguageChoice? {
            val mark = TrackChoiceFreshness.mark()
            if (cachedPlcMark == mark) return cachedPlc
            return streamChoiceService.getPlaybackLanguageChoice(item.data).also {
                cachedPlc = it
                cachedPlcMark = mark
            }
        }

        fun lookUpChosenTracks(
            itemId: UUID,
            item: BaseItem,
        ) {
            chosenStreamsJob?.cancel()
            chosenStreamsJob =
                viewModelScope.launchIO {
                    val prefs = userPreferencesService.getCurrent()
                    val pb = itemPlaybackRepository.loadItemPlayback(itemId)
                    val plc = languageChoice(item)
                    val result = itemPlaybackRepository.getChosenItemFromPlayback(item, pb, plc, prefs)
                    _state.update { it.copy(chosenStreams = result) }
                }
        }

        fun savePlayVersion(
            item: BaseItem,
            sourceId: UUID,
        ) {
            viewModelScope.launchIO {
                val prefs = userPreferencesService.getCurrent()
                val plc = languageChoice(item)
                val result = itemPlaybackRepository.savePlayVersion(item.id, sourceId)
                val chosen =
                    result?.let {
                        itemPlaybackRepository.getChosenItemFromPlayback(item, result, plc, prefs)
                    }
                _state.update { it.copy(chosenStreams = chosen) }
            }
        }

        fun saveTrackSelection(
            item: BaseItem,
            itemPlayback: ItemPlayback?,
            trackIndex: Int,
            type: MediaStreamType,
        ) {
            viewModelScope.launchIO {
                val prefs = userPreferencesService.getCurrent()
                val result =
                    itemPlaybackRepository.saveTrackSelection(
                        item = item,
                        itemPlayback = itemPlayback,
                        trackIndex = trackIndex,
                        type = type,
                    )
                val plc = languageChoice(item)
                val chosen =
                    result?.let {
                        itemPlaybackRepository.getChosenItemFromPlayback(item, result, plc, prefs)
                    }
                _state.update { it.copy(chosenStreams = chosen) }
            }
        }

        private var peopleInEpisodeJob: Job? = null
        private val peopleInEpisodeCache =
            CacheBuilder
                .newBuilder()
                .maximumSize(25)
                .build<UUID, Deferred<PeopleInItem>>()

        /**
         * The cast of the focused episode, for the row under the episodes.
         *
         * Speed plan step 9 (2026-11): the request used to go out the moment an episode took focus, so moving along a
         * season fetched every episode passed. Now it goes out only once focus has rested for [EPISODE_CAST_WAIT]; an
         * episode looked up before shows after the same wait without asking again.
         */
        suspend fun lookupPeopleInEpisode(item: BaseItem) {
            peopleInEpisodeJob?.cancel()
            if (state.value.peopleInEpisode.itemId != item.id) {
                _state.update { it.copy(peopleInEpisode = PeopleInItem()) }
                peopleInEpisodeJob =
                    viewModelScope.launch(ExceptionHandler()) {
                        delay(EPISODE_CAST_WAIT)
                        val result =
                            peopleInEpisodeCache
                                .get(item.id) {
                                    // In the page's scope, not this job's: moving on doesn't throw the answer away
                                    viewModelScope.async(WholphinDispatchers.IO) {
                                        val list =
                                            api.itemsApi
                                                .getItems(
                                                    GetItemsRequest(
                                                        ids = listOf(item.id),
                                                        fields = listOf(ItemFields.PEOPLE),
                                                        enableImages = false,
                                                        enableUserData = false,
                                                        enableTotalRecordCount = false,
                                                    ),
                                                ).content.items
                                                .firstOrNull()
                                                ?.people
                                                ?.map { Person.fromDto(context, it, api) }
                                                .orEmpty()
                                                .mergeRepeated()

                                        PeopleInItem(item.id, list)
                                    }
                                }
                        val peopleInEpisode = result.await()
                        _state.update { it.copy(peopleInEpisode = peopleInEpisode) }
                    }
            }
        }

        fun clearChosenStreams(
            item: BaseItem,
            chosenStreams: ChosenStreams?,
        ) {
            viewModelScope.launchIO {
                itemPlaybackRepository.deleteChosenStreams(chosenStreams)
                lookUpChosenTracks(item.id, item)
            }
        }

        fun deleteItem(item: BaseItem) {
            deleteItem(context, mediaManagementService, item) {
                viewModelScope.launchDefault {
                    if (item.type == BaseItemKind.SERIES) {
                        navigationManager.goBack()
                    } else if (seriesPageType == SeriesPageType.DETAILS) {
                        state.value.series.successValue?.let { series ->
                            val seasons = getSeasons(null).await()
                            if (seasons.isEmpty()) {
                                navigationManager.goBack()
                            } else {
                                _state.update { it.copy(seasons = seasons) }
                            }
                        }
                    } else {
                        position.value.let { (_, episodeIndex) ->
                            val eps = state.value.episodes as? EpisodeList.Success
                            if (eps != null) {
                                val pager = eps.episodes
                                val lastIndex = pager.lastIndex
                                pager.refreshPagesAfter(episodeIndex)
                                if (pager.isEmpty()) {
                                    navigationManager.goBack()
                                } else {
                                    if (episodeIndex == lastIndex) {
                                        // Deleted last episode, so need to move left
                                        _state.update {
                                            it.copy(
                                                episodes =
                                                    EpisodeList.Success(
                                                        eps.seasonId,
                                                        pager,
                                                        episodeIndex - 1,
                                                    ),
                                            )
                                        }
                                        position.update { it.copy(episodeRowIndex = episodeIndex - 1) }
                                    } else {
                                        _state.update {
                                            it.copy(
                                                episodes =
                                                    EpisodeList.Success(
                                                        eps.seasonId,
                                                        pager,
                                                        episodeIndex,
                                                    ),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        suspend fun canDelete(item: BaseItem): Boolean = mediaManagementService.canDelete(item)

        fun canDelete(
            item: BaseItem,
            appPreferences: AppPreferences,
        ): Boolean = mediaManagementService.canDelete(item, appPreferences)
    }

sealed interface EpisodeList {
    data object Loading : EpisodeList

    data class Error(
        val message: String? = null,
        val exception: Throwable? = null,
    ) : EpisodeList {
        constructor(exception: Throwable) : this(null, exception)
    }

    data class Success(
        val seasonId: UUID,
        val episodes: ApiRequestPager<GetEpisodesRequest>,
        val initialEpisodeIndex: Int,
    ) : EpisodeList
}

data class PeopleInItem(
    val itemId: UUID? = null,
    val people: List<Person> = listOf(),
)

enum class SeriesPageType {
    DETAILS,
    OVERVIEW,
}

private fun checkNumberOrId(
    targetNum: Int?,
    targetId: UUID?,
    item: BaseItem?,
): Boolean =
    equalsNotNull(targetId, item?.id) ||
        equalsNotNull(item?.indexNumber, targetNum) ||
        (targetNum != null && item?.data?.coversEpisodeNumber(targetNum) == true)

private fun checkParent(
    parentId: UUID?,
    parentIndex: Int?,
    item: BaseItem?,
) = if (parentId != null || parentIndex != null) {
    equalsNotNull(parentId, item?.data?.parentId) ||
        equalsNotNull(parentIndex, item?.data?.parentIndexNumber)
} else {
    true
}

/**
 * Find the index in the [list] where the item covers [targetNum] or its `id`==[targetId]
 *
 * If the list is smaller than its page size, then the entire dataset is cached and
 * [BlockingList.indexOfBlocking] is used, otherwise this function calls [findIndexByNumberOrId]
 */
suspend fun findIndexByNumberOrIdFast(
    targetNum: Int?,
    targetId: UUID?,
    list: ApiRequestPager<*>,
    parentId: UUID?,
    parentIndex: Int?,
): Int =
    if (list.size <= list.pageSize) {
        Timber.v("Using findIndexByNumberOrIdFast indexOfBlocking method")
        list.indexOfBlocking {
            checkNumberOrId(targetNum, targetId, it) &&
                checkParent(parentId, parentIndex, it)
        }
    } else {
        findIndexByNumberOrId(
            targetNum,
            targetId,
            list as BlockingList<BaseItem?>,
            parentId,
            parentIndex,
        )
    }

/**
 * Find the index in the [list] where the item covers [targetNum] or its `id`==[targetId]
 *
 * This is necessary in cases where items are missing. E.g. if looking for episode 4 but
 * episodes 2 & 3 is missing, then the index in the list for episode 4 will be `1`.
 *
 * @param targetNum the 1-index season or episode number
 * @param targetId the season or episode ID
 *
 * @return the index within [list] that matches, or zero if no match is found
 */
suspend fun findIndexByNumberOrId(
    targetNum: Int?,
    targetId: UUID?,
    list: BlockingList<BaseItem?>,
    parentId: UUID? = null,
    parentIndex: Int? = null,
): Int {
    Timber.v("Using findIndexByNumberOrId")
    // Adjust for 1-based numbers
    val listIndex = targetNum?.minus(1)?.coerceAtLeast(0)
    val index =
        if (targetId != null && (targetNum == null || listIndex !in list.indices)) {
            // No hint info, so have to check everything
            list
                .indexOfBlocking {
                    checkNumberOrId(targetNum, targetId, it)
                }.coerceAtLeast(0)
        } else if (listIndex != null && listIndex in list.indices) {
            searchList(listIndex, targetNum, targetId, list, parentId, parentIndex)
        } else {
            // An episode number is not a list offset: paired files can put it past list.size.
            list
                .indexOfBlocking {
                    targetNum != null && it?.data?.indexNumberEnd.gt(it?.indexNumber ?: Int.MAX_VALUE) &&
                        it?.data?.coversEpisodeNumber(targetNum) == true &&
                        checkParent(parentId, parentIndex, it)
                }.coerceAtLeast(0)
        }
    return index
}

private suspend fun searchList(
    listIndex: Int,
    targetNum: Int,
    targetId: UUID?,
    list: BlockingList<BaseItem?>,
    parentId: UUID?,
    parentIndex: Int?,
): Int {
    var index = listIndex
    var item = list.getBlocking(index)
    if ((parentId != null || parentIndex != null) && !checkParent(parentId, parentIndex, item)) {
        var leftIndex = listIndex - 1
        var rightIndex = listIndex + 1
        // Search before & after to find an episode with the right parent
        while (leftIndex in list.indices || rightIndex in list.indices) {
            if (leftIndex in list.indices) {
                val left = list.getBlocking(leftIndex)
                if (checkParent(parentId, parentIndex, left)) {
                    index = leftIndex
                    break
                }
            }
            if (rightIndex in list.indices) {
                val right = list.getBlocking(rightIndex)
                if (checkParent(parentId, parentIndex, right)) {
                    index = rightIndex
                    break
                }
            }
            leftIndex--
            rightIndex++
        }
        // Search for the right episode starting from this new one
        item = list.getBlocking(index)
    }
    if (checkNumberOrId(targetNum, targetId, item) && checkParent(parentId, parentIndex, item)) {
        return index
    }
    val num = item?.indexNumber
    if (num.lt(targetNum)) {
        for (i in listIndex + 1 until list.size) {
            val item = list.getBlocking(i)
            if (checkNumberOrId(targetNum, targetId, item) &&
                checkParent(parentId, parentIndex, item)
            ) {
                return i
            }
        }
        return 0
    } else if (num.gt(targetNum)) {
        for (i in listIndex - 1 downTo 0) {
            val item = list.getBlocking(i)
            if (checkNumberOrId(targetNum, targetId, item) &&
                checkParent(parentId, parentIndex, item)
            ) {
                return i
            }
        }
        return 0
    } else if (checkNumberOrId(targetNum, targetId, item) &&
        checkParent(parentId, parentIndex, item)
    ) {
        return index
    } else {
        return list
            .indexOfBlocking {
                checkNumberOrId(targetNum, targetId, it) &&
                    checkParent(parentId, parentIndex, item)
            }.coerceAtLeast(0)
    }
}

data class SeriesState(
    val series: DataLoadingState<BaseItem> = DataLoadingState.Pending,
    val seasons: List<BaseItem?> = emptyList(),
    val episodes: EpisodeList = EpisodeList.Loading,
    val trailers: List<Trailer> = emptyList(),
    val extras: List<ExtrasItem> = emptyList(),
    val people: List<Person> = emptyList(),
    val similar: List<BaseItem> = emptyList(),
    val canDeleteSeries: Boolean = false,
    val peopleInEpisode: PeopleInItem = PeopleInItem(),
    val discovered: List<DiscoverItem> = emptyList(),
    val discoverSeries: DiscoverItem? = null,
    val chosenStreams: ChosenStreams? = null,
    /** The kid page's Play button (null: none, or not a kid page) */
    val kidPlay: KidPlay? = null,
    /** Whether [series] has been confirmed by this page's live server read. */
    val verified: Boolean = false,
)
