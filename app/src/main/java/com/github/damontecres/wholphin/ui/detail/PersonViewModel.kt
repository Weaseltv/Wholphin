package com.github.damontecres.wholphin.ui.detail

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.DiscoverItem
import com.github.damontecres.wholphin.data.model.Person
import com.github.damontecres.wholphin.services.FavoriteWatchManager
import com.github.damontecres.wholphin.services.HomeFreshness
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.SavedHome
import com.github.damontecres.wholphin.services.SeerrService
import com.github.damontecres.wholphin.ui.ItemRowFields
import com.github.damontecres.wholphin.ui.components.isKidOrUnknown
import com.github.damontecres.wholphin.ui.detail.movie.MovieDetailsMemory
import com.github.damontecres.wholphin.ui.detail.movie.PersonDetailsMemory
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.util.ApiRequestPager
import com.github.damontecres.wholphin.util.DataLoadingState
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import com.github.damontecres.wholphin.util.RowLoadingState
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import timber.log.Timber
import java.util.UUID

/*
 * The person page's view model and state, moved out of the Compose file PersonPage.kt (no-Compose UI, 2026-11-22).
 */

@HiltViewModel(assistedFactory = PersonViewModel.Factory::class)
class PersonViewModel
    @AssistedInject
    constructor(
        private val api: ApiClient,
        val navigationManager: NavigationManager,
        private val serverRepository: ServerRepository,
        private val favoriteWatchManager: FavoriteWatchManager,
        private val seerrService: SeerrService,
        private val personMemory: PersonDetailsMemory,
        @Assisted val itemId: UUID,
    ) : ViewModel() {
        @AssistedFactory
        interface Factory {
            fun create(itemId: UUID): PersonViewModel
        }

        private val _state = MutableStateFlow(PersonState())
        val state: StateFlow<PersonState> = _state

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
        private var verifyJob: Job? = null

        private val memoryKey: MovieDetailsMemory.Key?
            get() {
                if (!fast || kidPage || owner == null || !currentSession) return null
                val dto = serverRepository.currentUserDto?.takeIf { it.id == owner.id } ?: return null
                val policy = dto.policy?.takeIf { SavedHome.permitsSnapshot(it) } ?: return null
                return MovieDetailsMemory.Key.of(owner, epoch, itemId, policy)
            }

        private fun openingPersonPreview(key: MovieDetailsMemory.Key?): BaseItem? {
            if (!fast || kidPage || owner == null || !currentSession || key == null) return null
            val dest = navigationManager.backStack.lastOrNull() as? Destination.MediaItem ?: return null
            val person: Person = dest.openingPerson ?: return null
            if (person.id != itemId) return null
            if (dest.openingEpoch != -1L && dest.openingEpoch != epoch) return null
            if (dest.openingUserId != null && dest.openingUserId != owner.id) return null
            return BaseItem(
                data =
                    BaseItemDto(
                        id = person.id,
                        type = BaseItemKind.PERSON,
                        name = person.name,
                        userData =
                            UserItemDataDto(
                                playbackPositionTicks = 0L,
                                playCount = 0,
                                isFavorite = person.favorite,
                                played = false,
                                key = "",
                                itemId = person.id,
                            ),
                    ),
                imageUrlOverride = person.imageUrl,
            )
        }

        private suspend fun requireSession() {
            currentCoroutineContext().ensureActive()
            if (!currentSession) throw CancellationException("Person session changed")
        }

        private suspend fun fetchPerson(): BaseItem {
            requireSession()
            val dto = api.userLibraryApi.getItem(itemId).content
            requireSession()
            check(dto.id == itemId) { "Unexpected person response" }
            return BaseItem(dto)
        }

        init {
            if (fast) personMemory.retainEpoch(epoch)
            viewModelScope.launch {
                serverRepository.sessionEpoch.first { it != epoch }
                verifyJob?.cancel()
                _state.value = PersonState()
            }

            val changes = HomeFreshness.mark()
            val started = personMemory.nanoTime()
            val key = memoryKey
            val remembered = key?.let { personMemory.get(it, changes) }
            val preview = remembered?.person ?: openingPersonPreview(key)
            if (preview != null && currentSession) {
                _state.value = PersonState(person = DataLoadingState.Success(preview), verified = false)
            }

            // Start Movie and Series credit rows in parallel with getItem(itemId) instead of waiting serially
            val moviesJob =
                fetchRow(itemId, BaseItemKind.MOVIE) { state, row ->
                    state.copy(movies = row)
                }
            val seriesJob =
                fetchRow(itemId, BaseItemKind.SERIES) { state, row ->
                    state.copy(series = row)
                }

            verifyJob =
                viewModelScope.launchIO {
                    try {
                        val person = fetchPerson()
                        val dto = person.data
                        _state.update {
                            val shown = (it.person as? DataLoadingState.Success)?.data?.takeIf { s -> fast && s == person }
                            it.copy(
                                person = DataLoadingState.Success(shown ?: person),
                                verified = true,
                            )
                        }
                        key?.let { personMemory.verified(it, person, MovieDetailsMemory.Stamp(changes, started)) }
                        if ((dto.movieCount ?: 0) == 0 && moviesJob.isActive) {
                            moviesJob.cancel()
                            _state.update { if (currentSession) it.copy(movies = RowLoadingState.Success(emptyList())) else it }
                        }
                        if ((dto.seriesCount ?: 0) == 0 && seriesJob.isActive) {
                            seriesJob.cancel()
                            _state.update { if (currentSession) it.copy(series = RowLoadingState.Success(emptyList())) else it }
                        }
                        if ((dto.episodeCount ?: 0) > 0) {
                            fetchRow(person.id, BaseItemKind.EPISODE) { state, row ->
                                state.copy(episodes = row)
                            }
                        } else {
                            _state.update { if (currentSession) it.copy(episodes = RowLoadingState.Success(emptyList())) else it }
                        }
                        // WeaselPlex has no Requests/Seerr rows on person pages: skip both Seerr calls entirely!
                        if (BuildConfig.FLAVOR != "weaselfin") {
                            viewModelScope.launchIO {
                                requireSession()
                                val results = seerrService.similar(person).orEmpty()
                                val discoverPerson = seerrService.discoverPerson(person)
                                if (currentSession) {
                                    _state.update {
                                        it.copy(
                                            discovered = results,
                                            discoverPerson = discoverPerson,
                                        )
                                    }
                                }
                            }
                        }
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.e(ex, "Error fetching person %s", itemId)
                        moviesJob.cancel()
                        seriesJob.cancel()
                        key?.let(personMemory::forget)
                        if (currentSession) {
                            _state.value = PersonState(person = DataLoadingState.Error(ex))
                        }
                    }
                }
        }

        private fun fetchRow(
            itemId: UUID,
            type: BaseItemKind,
            update: (PersonState, RowLoadingState) -> PersonState,
        ): Job =
            viewModelScope.launchIO {
                if (!currentSession) return@launchIO
                _state.update {
                    if (currentSession) update.invoke(it, RowLoadingState.Loading) else it
                }
                try {
                    val request =
                        GetItemsRequest(
                            personIds = listOf(itemId),
                            includeItemTypes = listOf(type),
                            fields = ItemRowFields,
                            recursive = true,
                            sortBy = listOf(ItemSortBy.PREMIERE_DATE, ItemSortBy.PRODUCTION_YEAR, ItemSortBy.SORT_NAME),
                            sortOrder = listOf(SortOrder.DESCENDING, SortOrder.DESCENDING, SortOrder.ASCENDING),
                        )
                    val pager =
                        ApiRequestPager(
                            api,
                            request,
                            GetItemsRequestHandler,
                            viewModelScope,
                            pageSize = 15,
                            useSeriesForPrimary = false,
                        ).init()
                    requireSession()
                    _state.update {
                        if (currentSession) update.invoke(it, RowLoadingState.Success(pager)) else it
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.e(ex, "Error fetching $type for $itemId")
                    if (currentSession) {
                        _state.update {
                            update.invoke(it, RowLoadingState.Error(ex))
                        }
                    }
                }
            }

        fun setFavorite(favorite: Boolean) {
            viewModelScope.launchIO {
                if (fast) verifyJob?.join()
                if (!currentSession || (fast && !state.value.verified)) return@launchIO
                val current = (state.value.person as? DataLoadingState.Success)?.data ?: return@launchIO
                if (current.favorite == favorite) return@launchIO
                val data = favoriteWatchManager.setFavorite(itemId, favorite)
                val updated =
                    if (fast && !kidPage && data.itemId == itemId) {
                        current.copy(data = current.data.copy(userData = data))
                    } else {
                        fetchPerson()
                    }
                if (currentSession) {
                    _state.update { it.copy(person = DataLoadingState.Success(updated)) }
                }
            }
        }
    }

data class PersonState(
    val person: DataLoadingState<BaseItem> = DataLoadingState.Pending,
    val movies: RowLoadingState = RowLoadingState.Pending,
    val series: RowLoadingState = RowLoadingState.Pending,
    val episodes: RowLoadingState = RowLoadingState.Pending,
    val discovered: List<DiscoverItem> = emptyList(),
    val discoverPerson: DiscoverItem? = null,
    val verified: Boolean = false,
)

fun rowTitle(
    prefix: String,
    state: RowLoadingState,
): String =
    if (state is RowLoadingState.Success) {
        "$prefix (${state.items.size})"
    } else {
        prefix
    }
