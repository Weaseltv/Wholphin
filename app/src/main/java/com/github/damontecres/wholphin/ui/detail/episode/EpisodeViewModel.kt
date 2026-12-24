package com.github.damontecres.wholphin.ui.detail.episode

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.data.ChosenStreams
import com.github.damontecres.wholphin.data.ItemPlaybackRepository
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.TrackChoiceFreshness
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.ItemPlayback
import com.github.damontecres.wholphin.services.BackdropService
import com.github.damontecres.wholphin.services.FavoriteWatchManager
import com.github.damontecres.wholphin.services.HomeFreshness
import com.github.damontecres.wholphin.services.MediaManagementService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.SavedHome
import com.github.damontecres.wholphin.services.ServerReportService
import com.github.damontecres.wholphin.services.StreamChoiceService
import com.github.damontecres.wholphin.services.ThemeSongPlayer
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.services.deleteItem
import com.github.damontecres.wholphin.ui.components.isKidOrUnknown
import com.github.damontecres.wholphin.ui.detail.KidTitlePage
import com.github.damontecres.wholphin.ui.detail.ResumeReload
import com.github.damontecres.wholphin.ui.detail.movie.EpisodeDetailsMemory
import com.github.damontecres.wholphin.ui.detail.movie.MovieDetailsMemory
import com.github.damontecres.wholphin.ui.launchDefault
import com.github.damontecres.wholphin.ui.launchIO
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
import kotlinx.coroutines.launch
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import timber.log.Timber
import java.util.UUID

@HiltViewModel(assistedFactory = EpisodeViewModel.Factory::class)
class EpisodeViewModel
    @AssistedInject
    constructor(
        private val api: ApiClient,
        @param:ApplicationContext private val context: Context,
        private val navigationManager: NavigationManager,
        val serverRepository: ServerRepository,
        val itemPlaybackRepository: ItemPlaybackRepository,
        val streamChoiceService: StreamChoiceService,
        val serverReportService: ServerReportService,
        private val themeSongPlayer: ThemeSongPlayer,
        private val favoriteWatchManager: FavoriteWatchManager,
        private val userPreferencesService: UserPreferencesService,
        private val backdropService: BackdropService,
        private val mediaManagementService: MediaManagementService,
        private val episodeMemory: EpisodeDetailsMemory,
        @Assisted val itemId: UUID,
    ) : ViewModel() {
        @AssistedFactory
        interface Factory {
            fun create(itemId: UUID): EpisodeViewModel
        }

        private val _state = MutableStateFlow(EpisodeState())
        val state: StateFlow<EpisodeState> = _state

        private val epoch = serverRepository.sessionEpoch.value
        private val owner = serverRepository.currentUser

        /** The kid design (owner 2026-10-23) for a kid or unknown session (fail closed); adults keep theirs */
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
        private var edit: Job? = null
        private var pendingPlay: Job? = null
        private var pendingAction: Job? = null
        private var openingConsumed = false

        private val memoryKey: MovieDetailsMemory.Key?
            get() {
                if (!fast || kidPage || owner == null || !currentSession) return null
                val dto = serverRepository.currentUserDto?.takeIf { it.id == owner.id } ?: return null
                val policy = dto.policy?.takeIf { SavedHome.permitsSnapshot(it) } ?: return null
                return MovieDetailsMemory.Key.of(owner, epoch, itemId, policy)
            }

        private fun openingPreview(key: MovieDetailsMemory.Key?): BaseItem? {
            if (!fast || kidPage || owner == null || !currentSession || key == null || openingConsumed) return null
            val dest = navigationManager.backStack.lastOrNull() as? Destination.MediaItem ?: return null
            val card = dest.openingCard ?: return null
            if (card.id != itemId || card.type != BaseItemKind.EPISODE) return null
            if (dest.openingEpoch != -1L && dest.openingEpoch != epoch) return null
            if (dest.openingUserId != null && dest.openingUserId != owner.id) return null
            return card
        }

        val canDelete = MutableStateFlow(false)

        private val resumeReload: ResumeReload

        init {
            if (fast) episodeMemory.retainEpoch(epoch)
            resumeReload =
                ResumeReload(viewModelScope, init(), failed = { state.value.episode is DataLoadingState.Error }) { init() }
            viewModelScope.launch {
                serverRepository.sessionEpoch.first { it != epoch }
                details?.cancel()
                edit?.cancel()
                pendingPlay?.cancel()
                pendingAction?.cancel()
                _state.value = EpisodeState()
                canDelete.value = false
            }
            if (!fast || !kidPage) {
                viewModelScope.launchDefault {
                    val verifiedEpisodes =
                        state.map { s ->
                            (s.episode as? DataLoadingState.Success<BaseItem>)?.data?.takeIf { s.verified }
                        }
                    mediaManagementService.collectCanDelete(
                        if (fast) verifiedEpisodes.distinctUntilChanged() else verifiedEpisodes,
                    ) { canDelete ->
                        this@EpisodeViewModel.canDelete.update { if (currentSession) canDelete else false }
                    }
                }
            }
        }

        /** The page resumed: reload, except on the resume that is the page opening ([ResumeReload]) */
        fun onResume() = resumeReload.onResume()

        private suspend fun requireSession() {
            currentCoroutineContext().ensureActive()
            if (!currentSession) throw CancellationException("Episode session changed")
        }

        private fun stillOnEpisode(): Boolean = (navigationManager.backStack.lastOrNull() as? Destination.MediaItem)?.itemId == itemId

        fun init(): Job {
            val changes = HomeFreshness.mark()
            val trackMark = TrackChoiceFreshness.mark()
            val started = episodeMemory.nanoTime()
            val previousEdit = edit
            val key = memoryKey
            val remembered =
                key
                    ?.takeIf { state.value.episode is DataLoadingState.Pending && currentSession }
                    ?.let { episodeMemory.get(it, changes, trackMark) }
            val preview =
                if (remembered == null && state.value.episode is DataLoadingState.Pending) {
                    openingPreview(key)
                } else {
                    null
                }
            openingConsumed = true
            details?.cancel()
            pendingPlay?.cancel()
            if (remembered != null && state.value.episode is DataLoadingState.Pending) {
                _state.value =
                    EpisodeState(
                        episode = DataLoadingState.Success(remembered.episode),
                        chosenStreams = remembered.chosenStreams,
                        verified = false,
                    )
                viewModelScope.launchIO {
                    requireSession()
                    backdropService.submit(remembered.episode, pauseFirst = false)
                }
            } else if (preview != null && state.value.episode is DataLoadingState.Pending) {
                _state.value =
                    EpisodeState(
                        episode = DataLoadingState.Success(preview),
                        chosenStreams = null,
                        verified = false,
                    )
                viewModelScope.launchIO {
                    requireSession()
                    backdropService.submit(preview, pauseFirst = false)
                }
            }

            return viewModelScope
                .launchIO {
                    if (fast) previousEdit?.join()
                    try {
                        requireSession()
                        // Overlap userPreferences + Room ItemPlayback lookup with HTTP getItem(itemId)
                        val prefsDeferred = async { userPreferencesService.getCurrent() }
                        val playbackDeferred = async(WholphinDispatchers.IO) { itemPlaybackRepository.loadItemPlayback(itemId) }
                        val dto = api.userLibraryApi.getItem(itemId).content
                        requireSession()
                        check(dto.id == itemId) { "Unexpected episode response" }
                        val item = BaseItem(dto)
                        val prefs = prefsDeferred.await()
                        val pb = playbackDeferred.await()
                        requireSession()
                        val chosenStreams = itemPlaybackRepository.resolveSelectedTracks(item, pb, prefs)
                        requireSession()
                        var published = item
                        _state.update {
                            val shown = (it.episode as? DataLoadingState.Success)?.data?.takeIf { s -> fast && s == item }
                            published = shown ?: item
                            it.copy(
                                episode = DataLoadingState.Success(published),
                                chosenStreams = chosenStreams,
                                verified = true,
                            )
                        }
                        key?.let {
                            episodeMemory.verified(
                                key = it,
                                episode = published,
                                stamp = MovieDetailsMemory.Stamp(changes, started),
                                chosenStreams = chosenStreams,
                                trackChoiceMark = TrackChoiceFreshness.mark(),
                            )
                        }
                        viewModelScope.launchIO {
                            requireSession()
                            backdropService.submit(published, pauseFirst = false)
                        }
                        if (kidPage && published.data.officialRating.isNullOrBlank()) loadSeriesRating(published)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.e(ex, "Error getting episode %s", itemId)
                        if (currentSession) {
                            key?.let(episodeMemory::forget)
                            _state.value = EpisodeState(episode = DataLoadingState.Error(ex))
                        }
                    }
                }.also { details = it }
        }

        /** The kid page's rating badge falls back to the series' rating when the episode has none */
        private suspend fun loadSeriesRating(episode: BaseItem) {
            val seriesId = episode.data.seriesId ?: return
            try {
                val rating =
                    api.itemsApi
                        .getItems(
                            GetItemsRequest(
                                ids = listOf(seriesId),
                                fields = emptyList(),
                                enableImages = false,
                                enableUserData = false,
                                enableTotalRecordCount = false,
                            ),
                        ).content.items
                        .firstOrNull()
                        ?.officialRating
                if (currentSession) _state.update { it.copy(seriesRating = rating) }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Couldn't get the series rating for episode %s", episode.id)
            }
        }

        private fun changeEpisode(change: suspend (BaseItem) -> Unit): Job {
            val loading = details
            val previous = edit
            return viewModelScope
                .launchIO {
                    if (fast) {
                        loading?.join()
                        previous?.join()
                    }
                    requireSession()
                    val s = state.value
                    val current = (s.episode as? DataLoadingState.Success)?.data
                    current?.takeIf { it.id == itemId && (!fast || s.verified) }?.let { change(it) }
                }.also { edit = it }
        }

        /** Strict verification gate: Play waits for live verification and any pending track edit. */
        fun play(positionMs: Long? = null) {
            if (!currentSession || pendingPlay?.isActive == true) return
            val loading = details
            pendingPlay =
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
                    val ep =
                        (s.episode as? DataLoadingState.Success)
                            ?.data
                            ?.takeIf { it.id == itemId && (!fast || s.verified) }
                            ?: return@launch
                    if (!stillOnEpisode()) return@launch
                    val start = positionMs ?: if (kidPage) KidTitlePage.episodePlay(ep.data).positionMs else ep.resumeMs
                    pendingPlay = null
                    navigateTo(Destination.Playback(ep.id, start))
                }
        }

        fun whenVerified(action: (BaseItem) -> Unit) {
            if (!currentSession || !stillOnEpisode()) return
            pendingAction?.cancel()
            pendingAction = null
            val current = state.value
            if (!fast || current.verified) {
                (current.episode as? DataLoadingState.Success)?.data?.takeIf { it.id == itemId }?.let(action)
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
                    if (loading?.isCancelled == true || !currentSession || !stillOnEpisode()) return@launch
                    val s = state.value
                    val ep = (s.episode as? DataLoadingState.Success)?.data?.takeIf { s.verified && it.id == itemId } ?: return@launch
                    pendingAction = null
                    action(ep)
                }
        }

        fun cancelPlay() {
            pendingPlay?.cancel()
            pendingPlay = null
            pendingAction?.cancel()
            pendingAction = null
        }

        private suspend fun afterChange(
            current: BaseItem,
            changedId: UUID,
            data: UserItemDataDto,
        ): BaseItem =
            if (fast && !kidPage && current.id == changedId && data.itemId == changedId) {
                current.copy(data = current.data.copy(userData = data))
            } else {
                api.userLibraryApi
                    .getItem(itemId)
                    .content
                    .let { BaseItem(it) }
            }

        fun setWatched(
            itemId: UUID,
            played: Boolean,
        ) = changeEpisode { current ->
            if (itemId == current.id && current.played == played) return@changeEpisode
            try {
                val updated = afterChange(current, itemId, favoriteWatchManager.setWatched(itemId, played))
                if (currentSession) _state.update { it.copy(episode = DataLoadingState.Success(updated)) }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.e(ex, "Error updating watch status for episode %s", itemId)
                showToast(context, "Error updating episode")
            }
        }

        fun setFavorite(
            itemId: UUID,
            favorite: Boolean,
        ) = changeEpisode { current ->
            if (itemId == current.id && current.favorite == favorite) return@changeEpisode
            try {
                val updated = afterChange(current, itemId, favoriteWatchManager.setFavorite(itemId, favorite))
                if (currentSession) _state.update { it.copy(episode = DataLoadingState.Success(updated)) }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.e(ex, "Error updating favorite for episode %s", itemId)
                showToast(context, "Error updating episode")
            }
        }

        fun savePlayVersion(
            item: BaseItem,
            sourceId: UUID,
        ) {
            changeEpisode { current ->
                if (item.id != current.id) return@changeEpisode
                val prefs = userPreferencesService.getCurrent()
                val plc = streamChoiceService.getPlaybackLanguageChoice(current.data)
                requireSession()
                val result = itemPlaybackRepository.savePlayVersion(current.id, sourceId)
                val chosen =
                    result?.let {
                        itemPlaybackRepository.getChosenItemFromPlayback(current, result, plc, prefs)
                    }
                if (currentSession) _state.update { it.copy(chosenStreams = chosen) }
            }
        }

        fun saveTrackSelection(
            item: BaseItem,
            itemPlayback: ItemPlayback?,
            trackIndex: Int,
            type: MediaStreamType,
        ) {
            changeEpisode { current ->
                if (item.id != current.id) return@changeEpisode
                val prefs = userPreferencesService.getCurrent()
                val result =
                    itemPlaybackRepository.saveTrackSelection(
                        item = current,
                        itemPlayback = if (fast) state.value.chosenStreams?.itemPlayback ?: itemPlayback else itemPlayback,
                        trackIndex = trackIndex,
                        type = type,
                    )
                val plc = streamChoiceService.getPlaybackLanguageChoice(current.data)
                requireSession()
                val chosen = itemPlaybackRepository.getChosenItemFromPlayback(current, result, plc, prefs)
                if (currentSession) _state.update { it.copy(chosenStreams = chosen) }
            }
        }

        fun maybePlayThemeSong(seriesId: UUID) {
            viewModelScope.launchIO {
                requireSession()
                themeSongPlayer.playThemeFor(seriesId, owner = this@EpisodeViewModel)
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
            changeEpisode { current ->
                itemPlaybackRepository.deleteChosenStreams(chosenStreams)
                requireSession()
                val result =
                    itemPlaybackRepository.getSelectedTracks(
                        itemId,
                        current,
                        userPreferencesService.getCurrent(),
                    )
                if (currentSession) _state.update { it.copy(chosenStreams = result) }
            }
        }

        fun deleteItem(item: BaseItem) {
            if (!currentSession) return
            deleteItem(context, mediaManagementService, item) {
                if (currentSession) navigationManager.goBack()
            }
        }
    }

data class EpisodeState(
    val episode: DataLoadingState<BaseItem> = DataLoadingState.Pending,
    val chosenStreams: ChosenStreams? = null,
    /** The kid page's rating fallback: the series' rating, when the episode has none */
    val seriesRating: String? = null,
    /** Whether [episode] and [chosenStreams] came from this page's live server read. */
    val verified: Boolean = false,
)
