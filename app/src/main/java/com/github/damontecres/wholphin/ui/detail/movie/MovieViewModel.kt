package com.github.damontecres.wholphin.ui.detail.movie

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.ChosenStreams
import com.github.damontecres.wholphin.data.ExtrasItem
import com.github.damontecres.wholphin.data.ItemPlaybackRepository
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.TrackChoiceFreshness
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.Chapter
import com.github.damontecres.wholphin.data.model.DiscoverItem
import com.github.damontecres.wholphin.data.model.ItemPlayback
import com.github.damontecres.wholphin.data.model.Person
import com.github.damontecres.wholphin.data.model.Trailer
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
import com.github.damontecres.wholphin.ui.detail.KidTitlePage
import com.github.damontecres.wholphin.ui.detail.ResumeReload
import com.github.damontecres.wholphin.ui.launchDefault
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.letNotEmpty
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.showToast
import com.github.damontecres.wholphin.util.DataLoadingState
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.jellyfin.sdk.model.api.request.GetSimilarItemsRequest
import timber.log.Timber
import java.util.UUID

@HiltViewModel(assistedFactory = MovieViewModel.Factory::class)
class MovieViewModel
    @AssistedInject
    constructor(
        private val api: ApiClient,
        private val seerrService: SeerrService,
        @param:ApplicationContext private val context: Context,
        private val navigationManager: NavigationManager,
        val serverRepository: ServerRepository,
        val itemPlaybackRepository: ItemPlaybackRepository,
        val streamChoiceService: StreamChoiceService,
        val serverReportService: ServerReportService,
        private val themeSongPlayer: ThemeSongPlayer,
        private val favoriteWatchManager: FavoriteWatchManager,
        private val peopleFavorites: PeopleFavorites,
        private val trailerService: TrailerService,
        private val extrasService: ExtrasService,
        private val userPreferencesService: UserPreferencesService,
        private val backdropService: BackdropService,
        private val mediaManagementService: MediaManagementService,
        private val memory: MovieDetailsMemory,
        @Assisted val itemId: UUID,
    ) : ViewModel() {
        @AssistedFactory
        interface Factory {
            fun create(itemId: UUID): MovieViewModel
        }

        private val _state = MutableStateFlow(MovieState())
        val state: StateFlow<MovieState> = _state

        private val epoch = serverRepository.sessionEpoch.value
        private val owner = serverRepository.currentUser
        internal val sessionEpoch: Long get() = epoch
        internal val ownerId: UUID? get() = owner?.id
        val kidPage: Boolean = isKidOrUnknown(owner)
        val currentSession: Boolean
            get() {
                if (epoch != serverRepository.sessionEpoch.value || owner == null) return false
                val user = serverRepository.currentUser ?: return false
                return owner.id == user.id && owner.serverId == user.serverId && owner.rowId == user.rowId &&
                    owner.policyState == user.policyState && owner.maxParentalRating == user.maxParentalRating
            }

        private val fast = PerfFeatures.navigation
        private var details: Job? = null
        private var optional: Job? = null
        private var backdrop: Job? = null
        private var edit: Job? = null
        private var pendingPlay: Job? = null

        /** The position [pendingPlay] was pressed for, as given to [play] */
        private var pendingPosition: Long? = null
        private val _playWaiting = MutableStateFlow(false)

        /** A pressed Play is still waiting for the server read or a stream choice being saved */
        val playWaiting: StateFlow<Boolean> = _playWaiting
        private var pendingAction: Job? = null
        private var loadedRows: LoadedRows? = null
        private var openingConsumed = false
        internal var lastVerifiedChanges: Long = -1L
            private set

        /** Adult pages only: kid and unknown profiles never see a remembered page ([MovieDetailsMemory]) */
        private val memoryKey: MovieDetailsMemory.Key?
            get() {
                if (!fast || kidPage || owner == null || !currentSession) return null
                val dto = serverRepository.currentUserDto?.takeIf { it.id == owner.id } ?: return null
                val policy = dto.policy?.takeIf { SavedHome.permitsSnapshot(it) } ?: return null
                return MovieDetailsMemory.Key.of(owner, epoch, itemId, policy)
            }

        /** Adult-only same-process card preview from the destination that opened this page. Never read for kid/unknown profiles. */
        private fun openingPreview(key: MovieDetailsMemory.Key?): BaseItem? {
            if (!fast || kidPage || owner == null || !currentSession || key == null || openingConsumed) return null
            val dest = navigationManager.backStack.lastOrNull() as? Destination.MediaItem ?: return null
            val card = dest.openingCard ?: return null
            if (card.id != itemId || card.type != dest.type) return null
            if (dest.openingEpoch != -1L && dest.openingEpoch != epoch) return null
            if (dest.openingUserId != null && dest.openingUserId != owner.id) return null
            return card
        }

        private data class LoadedRows(
            val movie: BaseItem,
            val changes: Long,
            val started: Long,
        )

        private val resumeReload: ResumeReload

        init {
            if (fast) memory.retainEpoch(epoch)
            resumeReload =
                ResumeReload(
                    viewModelScope,
                    init(),
                    failed = {
                        val loading = state.value.loading
                        loading is DataLoadingState.Error && loading.exception !is InaccessibleMovieException
                    },
                ) { init() }
            viewModelScope.launch {
                serverRepository.sessionEpoch.first { it != epoch }
                details?.cancel()
                optional?.cancel()
                backdrop?.cancel()
                edit?.cancel()
                pendingPlay?.cancel()
                pendingAction?.cancel()
                loadedRows = null
                lastVerifiedChanges = -1L
                _state.value = MovieState()
            }
            if (!fast || !kidPage) {
                viewModelScope.launchDefault {
                    // A remembered page offers no Delete until the server read confirms it
                    val movies = state.map { s -> s.movie?.takeIf { s.verified } }
                    mediaManagementService.collectCanDelete(if (fast) movies.distinctUntilChanged() else movies) { canDelete ->
                        _state.update { if (currentSession) it.copy(canDelete = canDelete) else it }
                    }
                }
            }
        }

        /** The page resumed: reload, except on the resume that is the page opening ([ResumeReload]) */
        fun onResume() = resumeReload.onResume()

        /** Pop-retained adult page went off-stack: stop background row/backdrop/playback work until reopened. */
        internal fun onKeptOnPop() {
            cancelPlay()
            optional?.cancel()
            backdrop?.cancel()
            release()
        }

        /** Pop-retained adult page is returning to the top: require fresh live verification before actions proceed. */
        internal fun reverifyOnReopen(): Job = initInternal(reopen = true)

        private suspend fun requireSession() {
            currentCoroutineContext().ensureActive()
            if (!currentSession) throw CancellationException("Movie session changed")
        }

        private suspend fun getMovie(): BaseItem {
            requireSession()
            val dto = api.userLibraryApi.getItem(itemId).content
            requireSession()
            check(dto.id == itemId) { "Unexpected movie response" }
            return BaseItem(dto)
        }

        private data class VerifyResult(
            val movie: BaseItem,
            val etagMatched: Boolean,
        )

        /**
         * Lean return verification (~450 B instead of ~7.5 KB full item): fetches live ETag, UserData, and CanDelete.
         * - Missing item -> fail closed (access revoked or deleted).
         * - Matching ETag -> merges live UserData + CanDelete into [remembered] (keeping instance when unchanged).
         * - Mismatched or missing ETag -> falls back seamlessly to full [getMovie].
         */
        private suspend fun verifyRememberedMovie(
            remembered: BaseItem,
            expectedEtag: String,
        ): VerifyResult {
            requireSession()
            val userId = owner?.id ?: return VerifyResult(getMovie(), etagMatched = false)
            val response =
                api.itemsApi.getItems(
                    GetItemsRequest(
                        userId = userId,
                        ids = listOf(itemId),
                        fields = listOf(ItemFields.ETAG, ItemFields.CAN_DELETE),
                        enableImages = false,
                        enableUserData = true,
                        enableTotalRecordCount = false,
                    ),
                )
            requireSession()
            val returned = response.content.items.firstOrNull()
            if (returned == null) {
                throw InaccessibleMovieException()
            }
            check(returned.id == itemId) { "Unexpected movie response" }
            if (returned.etag != null && returned.etag == expectedEtag) {
                val mergedDto =
                    remembered.data.copy(
                        userData = returned.userData ?: remembered.data.userData,
                        canDelete = returned.canDelete ?: remembered.data.canDelete,
                    )
                val resolved = if (mergedDto == remembered.data) remembered else remembered.copy(data = mergedDto)
                return VerifyResult(resolved, etagMatched = true)
            }
            return VerifyResult(getMovie(), etagMatched = false)
        }

        private suspend fun publish(change: (MovieState) -> MovieState) {
            requireSession()
            _state.update { if (currentSession) change(it) else it }
        }

        /**
         * Every open and resume reads the authorized item and its tracks, including on an optional-row hit. An adult
         * page that shows nothing yet synchronously previews the remembered page ([MovieDetailsMemory]) or the clicked
         * card ([Destination.MediaItem.openingCard]) with `verified = false`; the live read then confirms or replaces
         * it, and an error replaces it.
         */
        fun init(): Job = initInternal(reopen = false)

        private fun initInternal(reopen: Boolean): Job {
            val token = PerfTrace.token()
            val changes = HomeFreshness.mark()
            val trackMark = TrackChoiceFreshness.mark()
            val started = memory.nanoTime()
            val previousEdit = edit
            val previous = loadedRows
            val currentMovieBefore = state.value.movie
            val key = memoryKey
            val remembered =
                key
                    ?.takeIf { (state.value.loading is DataLoadingState.Pending || reopen) && currentSession }
                    ?.let { memory.get(it, changes, trackMark) }
            val preview =
                if (remembered == null && !reopen && state.value.loading is DataLoadingState.Pending) {
                    openingPreview(key)
                } else {
                    null
                }
            openingConsumed = true
            // A Play pressed while the page was still reading waits for the new read instead
            val pressed = pendingPlay?.isActive == true
            details?.cancel()
            optional?.cancel()
            backdrop?.cancel()
            pendingPlay?.cancel()
            // Synchronous initial preview for adult profiles only: eliminates Pending frame and lets Play take focus immediately.
            // Defer backdropService.submit until live verification completes so a cold backdrop resize/decode/Palette
            // never contends with getMovie() or verifyRememberedMovie() on the shared Jellyfin HTTP/2 connection.
            if (remembered != null && state.value.loading is DataLoadingState.Pending) {
                _state.value =
                    MovieState(
                        loading = DataLoadingState.Success(remembered.movie),
                        chosenStreams = remembered.chosenStreams,
                        verified = false,
                    )
                PerfTrace.stage("movie_remembered", token)
            } else if (preview != null && state.value.loading is DataLoadingState.Pending) {
                _state.value =
                    MovieState(
                        loading = DataLoadingState.Success(preview),
                        chosenStreams = null,
                        verified = false,
                    )
                PerfTrace.stage("movie_opening_preview", token)
            } else if (reopen) {
                _state.update { it.copy(verified = false) }
            }
            val leanCandidate =
                if (fast && !kidPage && key != null) {
                    remembered?.movie ?: (if (reopen) currentMovieBefore else null)
                } else {
                    null
                }
            val leanEtag = leanCandidate?.data?.etag
            val cachedStreams =
                if (fast && !kidPage && key != null && leanCandidate != null && leanEtag != null) {
                    remembered?.chosenStreams
                } else {
                    null
                }
            // A same-session resume keeps the focused page mounted while authorization,
            // progress and tracks refresh. A session change or a failed check clears it.
            return viewModelScope
                .launch {
                    if (fast) previousEdit?.join()
                    val result =
                        try {
                            withContext(WholphinDispatchers.IO) {
                                requireSession()
                                val preferences = if (fast && cachedStreams == null) async { userPreferencesService.getCurrent() } else null
                                val preloadedPlayback =
                                    if (fast && cachedStreams == null) {
                                        async(WholphinDispatchers.IO) { itemPlaybackRepository.loadItemPlayback(itemId) }
                                    } else {
                                        null
                                    }
                                val rememberedTracksJob =
                                    if (remembered != null && remembered.chosenStreams == null && state.value.movie === remembered.movie) {
                                        async {
                                            try {
                                                val prefs = checkNotNull(preferences).await()
                                                val pb = checkNotNull(preloadedPlayback).await()
                                                requireSession()
                                                val tracks = itemPlaybackRepository.resolveSelectedTracks(remembered.movie, pb, prefs)
                                                requireSession()
                                                _state.update {
                                                    if (!it.verified && it.movie === remembered.movie && key == memoryKey) {
                                                        it.copy(chosenStreams = tracks)
                                                    } else {
                                                        it
                                                    }
                                                }
                                                tracks
                                            } catch (ex: CancellationException) {
                                                throw ex
                                            } catch (ex: Exception) {
                                                Timber.w(ex, "Movie tracks wait for server read")
                                                null
                                            }
                                        }
                                    } else {
                                        null
                                    }
                                PerfTrace.stage("movie_fetch_start", token)
                                val verifiedResult =
                                    if (leanCandidate != null && leanEtag != null) {
                                        verifyRememberedMovie(leanCandidate, leanEtag)
                                    } else {
                                        VerifyResult(getMovie(), etagMatched = false)
                                    }
                                val movie = verifiedResult.movie
                                PerfTrace.stage("movie_fetched", token)
                                PerfTrace.stage("movie_tracks_start", token)
                                val tracks =
                                    when {
                                        cachedStreams != null && verifiedResult.etagMatched && TrackChoiceFreshness.mark() == trackMark -> {
                                            cachedStreams
                                        }

                                        rememberedTracksJob != null &&
                                            movie === remembered?.movie &&
                                            TrackChoiceFreshness.mark() == trackMark -> {
                                            rememberedTracksJob.await() ?: run {
                                                val prefs = preferences?.await() ?: userPreferencesService.getCurrent()
                                                requireSession()
                                                val pb =
                                                    if (preloadedPlayback != null) {
                                                        preloadedPlayback.await()
                                                    } else {
                                                        itemPlaybackRepository.loadItemPlayback(itemId)
                                                    }
                                                requireSession()
                                                itemPlaybackRepository.resolveSelectedTracks(movie, pb, prefs)
                                            }
                                        }

                                        else -> {
                                            val prefs = preferences?.await() ?: userPreferencesService.getCurrent()
                                            requireSession()
                                            if (fast) {
                                                val pb =
                                                    if (preloadedPlayback != null) {
                                                        preloadedPlayback.await()
                                                    } else {
                                                        itemPlaybackRepository.loadItemPlayback(itemId)
                                                    }
                                                requireSession()
                                                itemPlaybackRepository.resolveSelectedTracks(movie, pb, prefs)
                                            } else {
                                                itemPlaybackRepository.getSelectedTracks(itemId, movie, prefs)
                                            }
                                        }
                                    }
                                requireSession()
                                rememberedTracksJob?.cancel()
                                PerfTrace.stage("movie_tracks_ready", token)
                                val reuse =
                                    fast && !kidPage && previous != null && previous.changes == changes &&
                                        started - previous.started in 0 until MovieDetailsMemory.REUSE_NANOS && previous.movie == movie
                                val trailers = if (fast) emptyList() else trailerService.getRemoteTrailers(movie)
                                val chapters = if (fast) emptyList() else Chapter.fromDto(movie.data)
                                val success = DataLoadingState.Success(movie)
                                MovieState(success, trailers = trailers, chapters = chapters, chosenStreams = tracks) to reuse
                            }
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            if (currentSession) {
                                PerfTrace.stage("movie_fetch_failed", token)
                                key?.let(memory::forget)
                                loadedRows = null
                                lastVerifiedChanges = -1L
                                _state.value = MovieState(loading = DataLoadingState.Error(ex))
                            }
                            return@launch
                        }
                    requireSession()
                    val (fresh, reuse) = result
                    val read = checkNotNull(fresh.movie)
                    PerfTrace.stage("movie_ready", token)
                    // Remembered rows only for exactly the movie the server returned, with nothing changed since
                    val restored =
                        remembered?.rows?.takeIf {
                            !reuse && it.movie == read && HomeFreshness.mark() == changes && key == memoryKey
                        }
                    var movie = read
                    _state.update {
                        // An identical item (remembered or before a resume) keeps its instance, so its views stay bound
                        val shownItem = it.movie?.takeIf { shown -> fast && shown == read }
                        movie = shownItem ?: read
                        val verified =
                            it.copy(
                                loading = if (shownItem != null) it.loading else fresh.loading,
                                chosenStreams = fresh.chosenStreams,
                                trailers = if (fast) it.trailers else fresh.trailers,
                                chapters = if (fast) it.chapters else fresh.chapters,
                                verified = true,
                            )
                        restored?.let { rows ->
                            verified.copy(
                                trailers = rows.trailers,
                                chapters = rows.chapters,
                                people = rows.people,
                                extras = rows.extras,
                                similar = rows.similar,
                                discovered = rows.discovered,
                            )
                        } ?: verified
                    }
                    val finalTrackMark = TrackChoiceFreshness.mark()
                    key?.let {
                        memory.verified(
                            key = it,
                            movie = movie,
                            stamp = MovieDetailsMemory.Stamp(changes, started),
                            chosenStreams = fresh.chosenStreams,
                            trackChoiceMark = finalTrackMark,
                        )
                    }
                    lastVerifiedChanges = if (HomeFreshness.mark() == changes) changes else -1L
                    backdrop?.cancel()
                    backdrop =
                        viewModelScope.launchIO {
                            requireSession()
                            backdropService.submit(movie, pauseFirst = false)
                        }
                    if (restored != null) {
                        loadedRows = LoadedRows(movie, restored.stamp.changes, restored.stamp.startedNanos)
                        PerfTrace.stage("movie_rows_restored", token)
                    } else if (reuse) {
                        PerfTrace.stage("movie_rows_reused", token)
                    } else {
                        loadedRows = null
                        val loaded = movie
                        optional =
                            viewModelScope.launch {
                                if (loadRows(loaded, fresh.trailers) && fast && currentSession && !kidPage) {
                                    loadedRows = LoadedRows(loaded, changes, started)
                                    key?.let { rememberRows(it, loaded, MovieDetailsMemory.Stamp(changes, started)) }
                                }
                            }
                    }
                }.also {
                    details = it
                    if (pressed) play(pendingPosition)
                }
        }

        /** The optional rows now on the page, loaded for [movie] by requests that began at [stamp] */
        private fun rememberRows(
            key: MovieDetailsMemory.Key,
            movie: BaseItem,
            stamp: MovieDetailsMemory.Stamp,
        ) {
            val s = state.value
            if (!s.verified || s.movie != movie) return
            memory.rowsLoaded(
                key,
                MovieDetailsMemory.Rows(movie, s.trailers, s.chapters, s.people, s.extras, s.similar, s.discovered, stamp),
            )
        }

        /** Optional requests are siblings. A failed or cancelled sibling never makes the group reusable. */
        private suspend fun loadRows(
            movie: BaseItem,
            initialTrailers: List<Trailer>,
        ): Boolean =
            supervisorScope {
                val jobs = mutableListOf<Job>()
                if (!fast || !kidPage) {
                    jobs +=
                        launchIO {
                            requireSession()
                            val remote = if (fast) trailerService.getRemoteTrailers(movie) else initialTrailers
                            if (fast) {
                                val chapters = Chapter.fromDto(movie.data)
                                publish { it.copy(trailers = remote, chapters = chapters) }
                            }
                            trailerService.getLocalTrailers(movie).letNotEmpty { local ->
                                publish { it.copy(trailers = local + remote) }
                            }
                        }
                    jobs +=
                        launchIO {
                            requireSession()
                            val people = peopleFavorites.getPeopleFor(movie)
                            publish { it.copy(people = people) }
                        }
                    if ((movie.data.specialFeatureCount ?: 1) > 0) {
                        jobs +=
                            launchIO {
                                requireSession()
                                val extras = extrasService.getExtras(itemId)
                                publish { it.copy(extras = extras) }
                            }
                    } else if (state.value.extras.isNotEmpty()) {
                        publish { it.copy(extras = emptyList()) }
                    }
                    if (BuildConfig.FLAVOR != "weaselfin") {
                        jobs +=
                            launchIO {
                                requireSession()
                                val results = seerrService.similar(movie).orEmpty()
                                publish { it.copy(discovered = results) }
                            }
                    }
                }
                if (fast || state.value.similar.isEmpty()) {
                    jobs +=
                        launchIO {
                            requireSession()
                            val request = GetSimilarItemsRequest(userId = owner?.id, itemId = itemId, fields = ItemRowFields, limit = 25)
                            val similar =
                                api.libraryApi
                                    .getSimilarItems(request)
                                    .content.items
                                    .map { BaseItem(it) }
                            publish { it.copy(similar = similar) }
                        }
                }
                jobs.joinAll()
                jobs.none { it.isCancelled }
            }

        /** A just-saved stream choice must reach the playback repository before the player reads it. */
        private fun changeMovie(change: suspend (BaseItem) -> Unit): Job {
            val loading = details
            val previous = edit
            return viewModelScope
                .launchIO {
                    if (fast) {
                        loading?.join()
                        previous?.join()
                    }
                    requireSession()
                    // Never an edit based on a remembered page: a read replaced while it showed leaves it unconfirmed
                    val s = state.value
                    s.movie?.takeIf { it.id == itemId && (!fast || s.verified) }?.let { change(it) }
                }.also { edit = it }
        }

        /** Back changes the stack before the Fragment receives its hide callback. */
        private fun stillOnMovie() = (navigationManager.backStack.lastOrNull() as? Destination.MediaItem)?.itemId == itemId

        /** A null position means Play/Resume. Restart and chapter clicks always supply an explicit position. */
        fun play(positionMs: Long? = null) {
            if (!currentSession || pendingPlay?.isActive == true) return
            val loading = details
            pendingPosition = positionMs
            val play =
                viewModelScope.launch {
                    if (fast) {
                        loading?.join()
                        do {
                            val saving = edit
                            saving?.join()
                            if (loading !== details || loading?.isCancelled == true || !currentSession) return@launch
                        } while (saving !== edit)
                    }
                    requireSession()
                    val s = state.value
                    val movie = s.movie?.takeIf { it.id == itemId && (!fast || s.verified) } ?: return@launch
                    if (!stillOnMovie()) return@launch
                    val start = positionMs ?: if (kidPage) KidTitlePage.moviePlay(movie.data).positionMs else movie.resumeMs
                    pendingPlay = null
                    navigateTo(Destination.Playback(movie.id, start))
                }
            pendingPlay = play
            _playWaiting.value = play.isActive
            play.invokeOnCompletion { if (pendingPlay?.isActive != true) _playWaiting.value = false }
        }

        /** Leaving the page drops a Play or [whenVerified] action still waiting for the server read */
        fun cancelPlay() {
            pendingPlay?.cancel()
            pendingPlay = null
            pendingAction?.cancel()
            pendingAction = null
        }

        /**
         * More is available immediately for an already-confirmed page. A remembered page waits
         * for confirmation. A failed read, a session change or leaving drops the waiting action.
         */
        fun whenVerified(action: (BaseItem) -> Unit) {
            if (!currentSession || !stillOnMovie()) return
            pendingAction?.cancel()
            pendingAction = null
            val current = state.value
            if (!fast || current.verified) {
                current.movie?.takeIf { it.id == itemId }?.let(action)
                return
            }
            pendingAction =
                viewModelScope.launch {
                    var loading = details
                    while (true) {
                        loading?.join()
                        val latest = details
                        if (latest === loading) break
                        loading = latest
                    }
                    if (loading?.isCancelled == true || !currentSession || !stillOnMovie()) return@launch
                    val s = state.value
                    val movie = s.movie?.takeIf { s.verified && it.id == itemId } ?: return@launch
                    pendingAction = null
                    action(movie)
                }
        }

        /** The server's write response already contains this title's updated progress and favorite status. */
        private suspend fun afterChange(
            movie: BaseItem,
            changedId: UUID,
            data: UserItemDataDto,
        ): BaseItem =
            if (fast && !kidPage && movie.id == changedId && data.itemId == changedId) {
                movie.copy(data = movie.data.copy(userData = data))
            } else {
                getMovie()
            }

        // The button requested a particular outcome based on what was on screen. If another
        // device already did it, don't toggle it back or overwrite its progress.
        fun setWatched(
            itemId: UUID,
            played: Boolean,
        ) = changeMovie { current ->
            if (itemId == current.id && current.played == played) return@changeMovie
            try {
                val movie = afterChange(current, itemId, favoriteWatchManager.setWatched(itemId, played))
                publish { it.copy(loading = DataLoadingState.Success(movie)) }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.e(ex, "Error updating watch status for movie %s", itemId)
                showToast(context, "Something went wrong...")
            }
        }

        fun setFavorite(
            itemId: UUID,
            favorite: Boolean,
        ) = changeMovie { current ->
            if (itemId == current.id && current.favorite == favorite) return@changeMovie
            try {
                val movie = afterChange(current, itemId, favoriteWatchManager.setFavorite(itemId, favorite))
                publish { it.copy(loading = DataLoadingState.Success(movie)) }
                if (itemId != movie.id) {
                    val people = peopleFavorites.getPeopleFor(movie)
                    publish { it.copy(people = people) }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.e(ex, "Error updating favorite %s", itemId)
                showToast(context, "Something went wrong...")
            }
        }

        fun savePlayVersion(
            item: BaseItem,
            sourceId: UUID,
        ) {
            changeMovie { current ->
                if (item.id != current.id) return@changeMovie
                val prefs = userPreferencesService.getCurrent()
                val plc = streamChoiceService.getPlaybackLanguageChoice(current.data)
                requireSession()
                val result = itemPlaybackRepository.savePlayVersion(current.id, sourceId)
                val chosen =
                    result?.let {
                        itemPlaybackRepository.getChosenItemFromPlayback(current, result, plc, prefs)
                    }
                publish { it.copy(chosenStreams = chosen) }
                memoryKey?.let { memory.updateChosenStreams(it, current, chosen, TrackChoiceFreshness.mark()) }
            }
        }

        fun saveTrackSelection(
            item: BaseItem,
            itemPlayback: ItemPlayback?,
            trackIndex: Int,
            type: MediaStreamType,
        ) {
            changeMovie { current ->
                if (item.id != current.id) return@changeMovie
                val prefs = userPreferencesService.getCurrent()
                val plc = streamChoiceService.getPlaybackLanguageChoice(current.data)
                requireSession()
                val result =
                    itemPlaybackRepository.saveTrackSelection(
                        item = current,
                        itemPlayback = if (fast) state.value.chosenStreams?.itemPlayback ?: itemPlayback else itemPlayback,
                        trackIndex = trackIndex,
                        type = type,
                    )
                val chosen = itemPlaybackRepository.getChosenItemFromPlayback(current, result, plc, prefs)
                publish { it.copy(chosenStreams = chosen) }
                memoryKey?.let { memory.updateChosenStreams(it, current, chosen, TrackChoiceFreshness.mark()) }
            }
        }

        fun maybePlayThemeSong(itemId: UUID) {
            viewModelScope.launchIO {
                requireSession()
                themeSongPlayer.playThemeFor(itemId, owner = this@MovieViewModel)
                addCloseable {
                    themeSongPlayer.stop(owner = this@MovieViewModel)
                }
            }
        }

        fun release() {
            themeSongPlayer.stop(owner = this)
        }

        fun navigateTo(destination: Destination) {
            cancelPlay()
            if (!currentSession) return
            release()
            navigationManager.navigateTo(destination)
        }

        fun clearChosenStreams(chosenStreams: ChosenStreams?) {
            changeMovie { item ->
                if (chosenStreams != null && chosenStreams.itemId != item.id) return@changeMovie
                itemPlaybackRepository.deleteChosenStreams(chosenStreams)
                requireSession()
                val result = itemPlaybackRepository.getSelectedTracks(itemId, item, userPreferencesService.getCurrent())
                publish { it.copy(chosenStreams = result) }
                memoryKey?.let { memory.updateChosenStreams(it, item, result, TrackChoiceFreshness.mark()) }
            }
        }

        fun deleteItem(item: BaseItem) {
            if (!currentSession) return
            deleteItem(context, mediaManagementService, item) {
                if (currentSession) navigationManager.goBack()
            }
        }
    }

data class MovieState(
    val loading: DataLoadingState<BaseItem> = DataLoadingState.Pending,
    val trailers: List<Trailer> = emptyList(),
    val people: List<Person> = emptyList(),
    val chapters: List<Chapter> = emptyList(),
    val extras: List<ExtrasItem> = emptyList(),
    val similar: List<BaseItem> = emptyList(),
    val discovered: List<DiscoverItem> = emptyList(),
    val chosenStreams: ChosenStreams? = null,
    val canDelete: Boolean = false,
    /**
     * Whether [loading]'s movie and [chosenStreams] came from this page's own server read. False while a remembered
     * page shows ([MovieDetailsMemory]): it has no rows, Delete or Trailer then, and its actions wait for the read.
     */
    val verified: Boolean = false,
) {
    val movie: BaseItem? = (loading as? DataLoadingState.Success<BaseItem>)?.data
}

private class InaccessibleMovieException : IllegalStateException("Movie no longer accessible")
