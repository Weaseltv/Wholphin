package com.github.damontecres.wholphin.ui.detail

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.HomeRowConfig
import com.github.damontecres.wholphin.kids.isStaleSession
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.BackdropService
import com.github.damontecres.wholphin.services.FavoriteWatchManager
import com.github.damontecres.wholphin.services.HomeSettingsService
import com.github.damontecres.wholphin.services.MediaManagementService
import com.github.damontecres.wholphin.services.NavDrawerService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.RecentlyAddedShows
import com.github.damontecres.wholphin.services.ServerReportService
import com.github.damontecres.wholphin.services.StreamChoiceService
import com.github.damontecres.wholphin.services.ThemeSongPlayer
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.services.deleteItem
import com.github.damontecres.wholphin.ui.components.ContextMenuProvider
import com.github.damontecres.wholphin.ui.components.isKidOrUnknown
import com.github.damontecres.wholphin.ui.launchDefault
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.showToast
import com.github.damontecres.wholphin.ui.util.StringProvider
import com.github.damontecres.wholphin.ui.util.StringStringProvider
import com.github.damontecres.wholphin.util.ApiRequestPager
import com.github.damontecres.wholphin.util.BlockingList
import com.github.damontecres.wholphin.util.ExceptionHandler
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jellyfin.sdk.model.api.BaseItemKind
import timber.log.Timber
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds

/*
 * The More (MoreHomeRow) page's ViewModel and state, Compose-free (moved unchanged from HomeRowGrid.kt for the
 * no-Compose UI, 2026-11-22).
 */

@HiltViewModel(assistedFactory = HomeRowGridViewModel.Factory::class)
class HomeRowGridViewModel
    @AssistedInject
    constructor(
        @param:ApplicationContext private val context: Context,
        val serverRepository: ServerRepository,
        private val userPreferencesService: UserPreferencesService,
        private val navDrawerService: NavDrawerService,
        private val homeSettingsService: HomeSettingsService,
        private val favoriteWatchManager: FavoriteWatchManager,
        private val backdropService: BackdropService,
        private val navigationManager: NavigationManager,
        private val themeSongPlayer: ThemeSongPlayer,
        private val mediaManagementService: MediaManagementService,
        val streamChoiceService: StreamChoiceService,
        val serverReportService: ServerReportService,
        private val recentlyAddedShows: RecentlyAddedShows,
        @Assisted private val title: StringProvider,
        @Assisted private val rowConfig: HomeRowConfig,
    ) : ViewModel(),
        ContextMenuProvider {
        @AssistedFactory
        interface Factory {
            fun create(
                title: StringProvider,
                rowConfig: HomeRowConfig,
            ): HomeRowGridViewModel
        }

        private val opening =
            (navigationManager.backStack.lastOrNull() as? Destination.MoreHomeRow)
                ?.takeIf { it.config == rowConfig }
        private val initialRow =
            opening
                ?.openingRow
                ?.takeIf {
                    it.first == serverRepository.sessionEpoch.value && !isKidOrUnknown(serverRepository.currentUser)
                }?.second
        private val initialState = initialRow?.let { HomeRowGridState(it, true) } ?: HomeRowGridState()
        private val _state = MutableStateFlow(initialState)

        /** Recently Added TV Shows' page: its Season and Series cards' badges as in the row (owner 2026-12-09) */
        private val showsRow = RecentlyAddedShows.isShowsRow(rowConfig)

        private val initialShown: HomeRowGridState =
            if (showsRow) {
                val loaded = recentlyAddedShows.loaded.value
                if (loaded.isEmpty()) {
                    initialState
                } else {
                    initialState.copy(loading = recentlyAddedShows.withExtras(listOf(initialState.loading), loaded).single())
                }
            } else {
                initialState
            }

        val state: StateFlow<HomeRowGridState> =
            if (showsRow) {
                combine(_state, recentlyAddedShows.loaded) { state, loaded ->
                    if (loaded.isEmpty()) {
                        state
                    } else {
                        state.copy(loading = recentlyAddedShows.withExtras(listOf(state.loading), loaded).single())
                    }
                }.flowOn(WholphinDispatchers.Default)
                    .stateIn(viewModelScope, SharingStarted.Eagerly, initialShown)
            } else {
                _state
            }
        val navigationLibraries = navDrawerService.state

        /** Season and Series cards shown since the grid last stopped, the latest last (main thread only) */
        private val shownCards = LinkedHashMap<UUID, BaseItem>()
        private var countJob: Job? = null

        /**
         * A card came on screen. On Recently Added TV Shows' page, which can list hundreds, the cards on screen are
         * counted once the grid stops moving: [COUNT_AFTER] without another card, the [MAX_COUNTED] shown last. Holding
         * DOWN through the list doesn't count every card it passes.
         */
        fun onCardShown(item: BaseItem?) {
            if (!showsRow || item == null || (item.type != BaseItemKind.SEASON && item.type != BaseItemKind.SERIES)) return
            shownCards.remove(item.id)
            shownCards[item.id] = item
            countJob?.cancel()
            countJob =
                viewModelScope.launch {
                    delay(COUNT_AFTER)
                    val cards = shownCards.values.toList().takeLast(MAX_COUNTED)
                    shownCards.clear()
                    recentlyAddedShows.requestCards(viewModelScope, serverRepository.currentUser?.id, cards, withOverviews = false)
                }
        }

        private val expand = Channel<Unit>(Channel.CONFLATED)
        private val combined = rowConfig is HomeRowConfig.RecentlyAddedCombined || rowConfig is HomeRowConfig.ContinueWatchingCombined

        /** The whole list didn't load. The cards showing stay, and moving near their end tries again. */
        @Volatile
        private var failed = false

        fun onPosition(index: Int) {
            val row = state.value.loading as? HomeRowLoadingState.Success ?: return
            if (failed) {
                if (index >= row.items.size - RETRY_WITHIN) {
                    failed = false
                    load(from = row.items.size)
                }
                return
            }
            if (!combined || state.value.opening) return
            if (index >= row.items.size - 20) expand.trySend(Unit)
        }

        init {
            when (rowConfig) {
                is HomeRowConfig.Genres,
                is HomeRowConfig.Studios,
                -> {
                    // Genres & Studios will be looked up by another ViewModel
                    _state.update {
                        it.copy(
                            loading =
                                HomeRowLoadingState.Success(
                                    title,
                                    emptyList(),
                                    rowConfig.viewOptions,
                                ),
                        )
                    }
                }

                else -> {
                    load(from = opening?.initialPosition ?: 0)
                }
            }
        }

        /** Whether there are cards to keep after a failed load; tells the viewer the list isn't complete */
        private suspend fun keepCards(tell: Boolean): Boolean {
            if (_state.value.loading !is HomeRowLoadingState.Success) return false
            failed = true
            if (tell) showToast(context, context.getString(R.string.pinned_server_error))
            return true
        }

        private fun load(from: Int) {
            viewModelScope.launchDefault {
                try {
                    val preferences = userPreferencesService.getCurrent()
                    val prefs = preferences.appPreferences.homePagePreferences
                    serverRepository.currentUserDto?.let { userDto ->
                        val epoch = serverRepository.sessionEpoch.value
                        // Latest and combined Next Up do not support stable offsets. Grow the globally sorted
                        // prefix as the viewer reaches it, keeping the current grid usable during expansion.
                        var limit = if (combined) (from + 36).coerceIn(60, 1000) else 1000
                        val libraries =
                            if (combined) {
                                emptyList()
                            } else {
                                navDrawerService.state.value.allLibraries
                                    .ifEmpty { navDrawerService.getAllUserLibraries(userDto.id) }
                            }
                        var labels: Job? = null
                        while (epoch == serverRepository.sessionEpoch.value) {
                            val result =
                                homeSettingsService.fetchDataForRow(
                                    row = rowConfig,
                                    scope = viewModelScope,
                                    prefs = prefs,
                                    userDto = userDto,
                                    libraries = libraries,
                                    isRefresh = true,
                                    limit = limit,
                                    usePaging = true,
                                    deferLabels = combined,
                                )
                            if (epoch != serverRepository.sessionEpoch.value) return@launchDefault
                            if (result is HomeRowLoadingState.Error && keepCards(tell = true)) return@launchDefault
                            val previous = (_state.value.loading as? HomeRowLoadingState.Success)?.items
                            if (combined && previous != null && !_state.value.opening &&
                                (result !is HomeRowLoadingState.Success || result.items.size < previous.size)
                            ) {
                                break
                            }
                            _state.update { it.copy(loading = result, opening = false) }
                            if (rowConfig is HomeRowConfig.ContinueWatchingCombined && result is HomeRowLoadingState.Success) {
                                labels?.cancel()
                                labels =
                                    launch(WholphinDispatchers.IO) {
                                        try {
                                            val available =
                                                navDrawerService.state.value.allLibraries.ifEmpty {
                                                    navDrawerService.getAllUserLibraries(userDto.id)
                                                }
                                            val cards =
                                                homeSettingsService.resolveItemLibraries(
                                                    result.items.filterNotNull(),
                                                    userDto.id,
                                                    available,
                                                )
                                            _state.update {
                                                if (it.loading !== result || epoch != serverRepository.sessionEpoch.value) {
                                                    it
                                                } else {
                                                    it.copy(loading = result.copy(items = cards))
                                                }
                                            }
                                        } catch (ex: CancellationException) {
                                            throw ex
                                        } catch (ex: Exception) {
                                            Timber.w(ex, "More library labels unavailable")
                                        }
                                    }
                            }
                            if (!combined || limit == 1000 || result !is HomeRowLoadingState.Success || result.items.size < limit) break
                            expand.receive()
                            limit = (limit * 2).coerceAtMost(1000)
                        }
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.e(ex, "Error fetching: %s", rowConfig)
                    if (keepCards(tell = !ex.isStaleSession())) return@launchDefault
                    _state.update {
                        it.copy(
                            loading =
                                HomeRowLoadingState.Error(
                                    title,
                                    null,
                                    ex,
                                ),
                        )
                    }
                }
            }
        }

        override fun setWatched(
            position: Int,
            itemId: UUID,
            played: Boolean,
        ) {
            viewModelScope.launch(ExceptionHandler() + WholphinDispatchers.IO) {
                favoriteWatchManager.setWatched(itemId, played)
                (state.value.loading as? HomeRowLoadingState.Success)?.let {
                    (it.items as? ApiRequestPager<*>)?.refreshItem(position, itemId)
                }
            }
        }

        override fun setFavorite(
            position: Int,
            itemId: UUID,
            favorite: Boolean,
        ) {
            viewModelScope.launch(ExceptionHandler() + WholphinDispatchers.IO) {
                favoriteWatchManager.setFavorite(itemId, favorite)
                (state.value.loading as? HomeRowLoadingState.Success)?.let {
                    (it.items as? ApiRequestPager<*>)?.refreshItem(position, itemId)
                }
            }
        }

        override fun sendReportFor(itemId: UUID) = serverReportService.sendMediaReportFor(itemId)

        fun updateBackdrop(item: BaseItem) {
            viewModelScope.launchIO {
                backdropService.submit(item)
            }
        }

        /**
         * Navigate to a random item from this row
         */
        fun onClickRandom() {
            viewModelScope.launchIO {
                try {
                    val items = (state.value.loading as? HomeRowLoadingState.Success)?.items ?: return@launchIO

                    @Suppress("UNCHECKED_CAST")
                    val random =
                        (items as? BlockingList<BaseItem?>)?.randomBlocking()
                            ?: items.filterNotNull().randomOrNull()
                    Timber.d("Got random item: %s", random?.id)
                    random?.let { navigateTo(stampDestination(it.destination())) }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.e(ex, "Error getting random")
                    showToast(context, "Error: ${ex.localizedMessage}")
                }
            }
        }

        fun stampDestination(destination: Destination): Destination {
            val epoch = serverRepository.sessionEpoch.value
            val userId = serverRepository.currentUser?.id
            when (destination) {
                is Destination.MediaItem -> destination.stampOpening(epoch, userId)
                is Destination.SeriesOverview -> destination.stampOpening(epoch, userId)
                else -> Unit
            }
            return destination
        }

        override fun isAdministrator(): Boolean = serverRepository.currentUserDto?.policy?.isAdministrator == true

        override fun navigateTo(destination: Destination) {
            navigationManager.navigateTo(destination)
        }

        override fun canDelete(
            item: BaseItem,
            appPreferences: AppPreferences,
        ): Boolean = mediaManagementService.canDelete(item, appPreferences)

        override fun deleteItem(
            index: Int,
            item: BaseItem,
        ) {
            deleteItem(context, mediaManagementService, item) {
                viewModelScope.launchDefault {
                    // TODO refresh
                }
            }
        }
    }

/** How long the "View more" grid stays still before its cards on screen are counted */
private val COUNT_AFTER = 300.milliseconds

/** At most this many cards counted per stop: a screenful and the rows bound beside it */
private const val MAX_COUNTED = 48

/** This close to the last card (two rows of posters) a list that didn't load is asked for again */
private const val RETRY_WITHIN = 12

data class HomeRowGridState(
    val loading: HomeRowLoadingState = HomeRowLoadingState.Pending(StringStringProvider("")),
    val opening: Boolean = false,
)
