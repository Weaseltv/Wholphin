package com.github.damontecres.wholphin.ui.detail

import android.content.Context
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.filter.FilterValueOption
import com.github.damontecres.wholphin.data.filter.ItemFilterBy
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.GetItemsFilter
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.LibraryDisplayInfo
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.BackdropService
import com.github.damontecres.wholphin.services.FavoriteWatchManager
import com.github.damontecres.wholphin.services.FilterOptionCache
import com.github.damontecres.wholphin.services.LibraryDisplayInfoCache
import com.github.damontecres.wholphin.services.MediaManagementService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PlaylistCreator
import com.github.damontecres.wholphin.services.SavedHome
import com.github.damontecres.wholphin.services.ServerReportService
import com.github.damontecres.wholphin.services.deleteItem
import com.github.damontecres.wholphin.ui.SlimItemFields
import com.github.damontecres.wholphin.ui.components.isKidOrUnknown
import com.github.damontecres.wholphin.ui.data.SortAndDirection
import com.github.damontecres.wholphin.ui.launchDefault
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.main.settings.MoveDirection
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.showToast
import com.github.damontecres.wholphin.ui.toServerString
import com.github.damontecres.wholphin.util.ApiRequestPager
import com.github.damontecres.wholphin.util.ExceptionHandler
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.extensions.playlistsApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.MediaType
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import timber.log.Timber
import java.util.UUID

/*
 * The playlist page's view model and state, moved out of the Compose file PlaylistDetails.kt (no-Compose UI,
 * 2026-11-22). FilterAndSort lost its Compose @Immutable annotation; nothing else changed.
 */

@HiltViewModel(assistedFactory = PlaylistViewModel.Factory::class)
class PlaylistViewModel
    @AssistedInject
    constructor(
        @param:ApplicationContext internal val context: Context,
        internal val api: ApiClient,
        internal val navigationManager: NavigationManager,
        internal val mediaManagementService: MediaManagementService,
        private val backdropService: BackdropService,
        private val serverRepository: ServerRepository,
        private val libraryDisplayInfoCache: LibraryDisplayInfoCache,
        private val favoriteWatchManager: FavoriteWatchManager,
        private val serverReportService: ServerReportService,
        private val filterOptionCache: FilterOptionCache,
        private val playlistCreator: PlaylistCreator,
        @Assisted internal val itemId: UUID,
    ) : ViewModel() {
        @AssistedFactory
        interface Factory {
            fun create(itemId: UUID): PlaylistViewModel
        }

        val state = MutableStateFlow(PlaylistDetailsState())

        private val epoch = serverRepository.sessionEpoch.value
        private val fast = PerfFeatures.navigation
        private var opening: Job? = null
        private var pendingPlay: Job? = null

        init {
            openingPreview()?.let { preview ->
                state.value = PlaylistDetailsState(playlist = preview, loading = LoadingState.Loading)
            }
            init()
        }

        private fun openingPreview(): BaseItem? {
            if (!fast) return null
            val user = serverRepository.currentUser ?: return null
            if (isKidOrUnknown(user)) return null
            val dto = serverRepository.currentUserDto?.takeIf { it.id == user.id } ?: return null
            if (!SavedHome.permitsSnapshot(dto.policy)) return null
            val dest = navigationManager.backStack.lastOrNull() as? Destination.MediaItem ?: return null
            val card = dest.openingCard ?: return null
            if (card.id != itemId || card.type != BaseItemKind.PLAYLIST) return null
            if (dest.openingEpoch != -1L && dest.openingEpoch != epoch) return null
            if (dest.openingUserId != null && dest.openingUserId != user.id) return null
            return card
        }

        private suspend fun fetchCanEdit(user: JellyfinUser?): Boolean =
            user?.let { u ->
                try {
                    val permission by api.playlistsApi.getPlaylistUser(itemId, u.id)
                    permission.canEdit
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: InvalidStatusException) {
                    if (ex.status == 404) {
                        // Server will return this if no permission exists
                        Timber.w(
                            "User doesn't have permission to edit playlist %s",
                            itemId,
                        )
                    } else {
                        Timber.e(
                            ex,
                            "Error checking user permission for playlist %s",
                            itemId,
                        )
                    }
                    false
                } catch (ex: Exception) {
                    Timber.e(
                        ex,
                        "Error checking user permission for playlist %s",
                        itemId,
                    )
                    false
                }
            } ?: false

        private fun init() {
            state.update { it.copy(loading = LoadingState.Loading) }
            val user = serverRepository.currentUser
            opening =
                viewModelScope.launchDefault {
                    // Break the 4-step serial waterfall: fetch playlist metadata, edit permission, and items in parallel at t = 0
                    val playlistDeferred =
                        async(WholphinDispatchers.IO) {
                            api.userLibraryApi
                                .getItem(itemId)
                                .content
                                .let { BaseItem(it, false) }
                        }
                    val canEditDeferred =
                        async(WholphinDispatchers.IO) {
                            fetchCanEdit(user)
                        }
                    val itemsJob =
                        launch(WholphinDispatchers.IO) {
                            val libraryDisplayInfo =
                                user?.let { u ->
                                    libraryDisplayInfoCache.getCached(u, itemId)
                                        ?: libraryDisplayInfoCache.getItem(u, itemId)
                                }
                            val filter = libraryDisplayInfo?.filter ?: GetItemsFilter()
                            val sortAndDirection =
                                libraryDisplayInfo?.sortAndDirection ?: SortAndDirection(
                                    ItemSortBy.DEFAULT,
                                    SortOrder.ASCENDING,
                                )
                            loadItems(filter, sortAndDirection, persist = false).join()
                        }
                    try {
                        val playlist = playlistDeferred.await()
                        state.update { it.copy(playlist = playlist, verified = true) }
                        val canEdit = canEditDeferred.await()
                        state.update { it.copy(canEdit = canEdit) }
                        itemsJob.join()
                        determineMediaType()
                    } catch (ex: CancellationException) {
                        playlistDeferred.cancel()
                        canEditDeferred.cancel()
                        itemsJob.cancel()
                        throw ex
                    } catch (ex: Exception) {
                        playlistDeferred.cancel()
                        canEditDeferred.cancel()
                        itemsJob.cancel()
                        Timber.e(ex, "Error fetching playlist %s", itemId)
                        state.update { it.copy(items = emptyList(), loading = LoadingState.Error(ex), verified = false) }
                    }
                }
        }

        /**
         * Play or Shuffle: at once on a confirmed playlist, else as soon as the page has finished opening (which also
         * settles its media type and saved sort). A failed read, a changed session or leaving the page drops it.
         */
        fun whenVerified(action: (BaseItem) -> Unit) {
            cancelPendingPlay()
            val current = state.value
            if (current.verified) {
                current.playlist?.let(action)
                return
            }
            pendingPlay =
                viewModelScope.launch {
                    opening?.join()
                    val opened = state.value
                    if (!opened.verified || epoch != serverRepository.sessionEpoch.value) return@launch
                    pendingPlay = null
                    opened.playlist?.let(action)
                }
        }

        fun cancelPendingPlay() {
            pendingPlay?.cancel()
            pendingPlay = null
        }

        fun loadItems(
            filter: GetItemsFilter,
            sortAndDirection: SortAndDirection,
            persist: Boolean = true,
        ) = viewModelScope.launchIO {
            viewModelScope.launchIO { backdropService.clearBackdrop() }
            state.update {
                it.copy(
                    loading = LoadingState.Loading,
                    filterAndSort = FilterAndSort(filter, sortAndDirection),
                )
            }

            serverRepository.currentUser?.let { user ->
                if (persist) {
                    val libraryDisplayInfo =
                        (libraryDisplayInfoCache.getCached(user, itemId) ?: libraryDisplayInfoCache.getItem(user, itemId))?.copy(
                            filter = filter,
                            sort = sortAndDirection.sort,
                            direction = sortAndDirection.direction,
                        )
                            ?: LibraryDisplayInfo(
                                userId = user.rowId,
                                itemId = itemId.toServerString(),
                                sort = sortAndDirection.sort,
                                direction = sortAndDirection.direction,
                                filter = filter,
                                viewOptions = null,
                            )
                    libraryDisplayInfoCache.saveItemDebounced(libraryDisplayInfo)
                }

                val request =
                    filter.applyTo(
                        GetItemsRequest(
                            parentId = itemId,
                            userId = user.id,
                            fields = SlimItemFields,
                            sortBy = listOf(sortAndDirection.sort),
                            sortOrder = listOf(sortAndDirection.direction),
                        ),
                    )
                try {
                    val pager =
                        ApiRequestPager(
                            api,
                            request,
                            GetItemsRequestHandler,
                            viewModelScope,
                        ).init()
                    state.update {
                        it.copy(
                            items = pager,
                            loading = LoadingState.Success,
                        )
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.e(ex, "Error fetching playlist %s", itemId)
                    state.update {
                        it.copy(
                            items = emptyList(),
                            loading = LoadingState.Error(ex),
                        )
                    }
                }
            }
        }

        /**
         * This method tries to determine the [MediaType] of a playlist
         *
         * In theory, the server will set the type, but sometimes it doesn't
         */
        private suspend fun determineMediaType() {
            // Use the type the server says
            var mediaType =
                state.value.playlist
                    ?.data
                    ?.mediaType ?: MediaType.UNKNOWN
            mediaType =
                if (mediaType == MediaType.UNKNOWN) {
                    // Otherwise, if a most of the list is one type, we can assume that type
                    val pager = (state.value.items as? ApiRequestPager<*>)
                    if (pager != null && pager.size <= 50) {
                        val types =
                            (0..<50.coerceAtMost(pager.size)).groupBy { index ->
                                val pagerItem = pager.getBlocking(index)
                                when (pagerItem?.type) {
                                    BaseItemKind.AUDIO -> MediaType.AUDIO

                                    BaseItemKind.VIDEO,
                                    BaseItemKind.EPISODE,
                                    BaseItemKind.MOVIE,
                                    BaseItemKind.BOX_SET,
                                    -> MediaType.VIDEO

                                    else -> MediaType.UNKNOWN
                                }
                            }
                        if (types.keys.size == 1) {
                            types.keys.first()
                        } else {
                            MediaType.UNKNOWN
                        }
                    } else {
                        MediaType.UNKNOWN
                    }
                } else {
                    mediaType
                }
            Timber.d("mediaType=%s", mediaType)
            state.update {
                it.copy(mediaType = mediaType)
            }
        }

        suspend fun getFilterOptionValues(filterOption: ItemFilterBy<*>): List<FilterValueOption> =
            filterOptionCache.getFilterOptionValues(
                itemId,
                filterOption,
            )

        fun updateBackdrop(item: BaseItem) {
            viewModelScope.launchIO {
                backdropService.submit(item)
            }
        }

        fun setWatched(
            itemId: UUID,
            played: Boolean,
        ) = viewModelScope.launch(ExceptionHandler() + WholphinDispatchers.IO) {
            favoriteWatchManager.setWatched(itemId, played)
        }

        fun setFavorite(
            itemId: UUID,
            favorite: Boolean,
        ) = viewModelScope.launch(ExceptionHandler() + WholphinDispatchers.IO) {
            favoriteWatchManager.setFavorite(itemId, favorite)
        }

        fun sendMediaReport(itemId: UUID) {
            viewModelScope.launchDefault { serverReportService.sendMediaReportFor(itemId) }
        }

        fun canDelete(
            item: BaseItem,
            appPreferences: AppPreferences,
        ): Boolean = mediaManagementService.canDelete(item, appPreferences)

        fun deleteItem(item: BaseItem) {
            deleteItem(context, mediaManagementService, item) {
                if (item.id == itemId) {
                    navigationManager.goBack()
                } else {
                    init()
                }
            }
        }

        /** The video player is the only player, and it skips audio tracks one at a time: say so once instead. */
        fun audioNotSupported() {
            viewModelScope.launchIO { showToast(context, "Audio playlists are not supported", Toast.LENGTH_SHORT) }
        }

        fun removeFromPlaylist(
            index: Int,
            itemId: UUID,
        ) {
            viewModelScope.launchIO {
                try {
                    playlistCreator.removeFromServerPlaylist(
                        playlistId = this@PlaylistViewModel.itemId,
                        itemId = itemId,
                    )
                    (state.value.items as? ApiRequestPager<*>)?.refreshPagesAfter(index)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.e(
                        ex,
                        "Error removing %s from playlist %s",
                        itemId,
                        this@PlaylistViewModel.itemId,
                    )
                    showToast(context, "Error: ${ex.localizedMessage}")
                }
            }
        }

        fun onMoveItem(
            index: Int,
            itemId: UUID,
            direction: MoveDirection,
        ) {
            viewModelScope.launchIO {
                val newIndex = index + if (direction == MoveDirection.UP) -1 else 1
                api.playlistsApi.moveItem(
                    playlistId = this@PlaylistViewModel.itemId.toServerString(),
                    itemId = itemId.toServerString(),
                    newIndex = newIndex,
                )
                (state.value.items as? ApiRequestPager<*>)?.refreshPagesAfter(index - 1)
            }
        }
    }

data class FilterAndSort(
    val filter: GetItemsFilter,
    val sortAndDirection: SortAndDirection,
)

data class PlaylistDetailsState(
    val playlist: BaseItem? = null,
    val mediaType: MediaType = MediaType.UNKNOWN,
    val items: List<BaseItem?> = emptyList(),
    val filterAndSort: FilterAndSort =
        FilterAndSort(
            filter = GetItemsFilter(),
            sortAndDirection =
                SortAndDirection(
                    ItemSortBy.DEFAULT,
                    SortOrder.ASCENDING,
                ),
        ),
    val loading: LoadingState = LoadingState.Pending,
    val canEdit: Boolean = false,
    val verified: Boolean = false,
)
