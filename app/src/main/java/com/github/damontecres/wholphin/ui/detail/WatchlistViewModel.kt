package com.github.damontecres.wholphin.ui.detail

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.filter.FilterValueOption
import com.github.damontecres.wholphin.data.filter.ItemFilterBy
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.GetItemsFilter
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.LibraryDisplayInfo
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.widget.card.AlphabetPickerView
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.BackdropService
import com.github.damontecres.wholphin.services.FavoriteWatchManager
import com.github.damontecres.wholphin.services.FilterOptionCache
import com.github.damontecres.wholphin.services.HomeFreshness
import com.github.damontecres.wholphin.services.HomeSettingsService
import com.github.damontecres.wholphin.services.ImageUrlService
import com.github.damontecres.wholphin.services.LibraryDisplayInfoCache
import com.github.damontecres.wholphin.services.MediaManagementService
import com.github.damontecres.wholphin.services.NavDrawerService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.services.SavedHome
import com.github.damontecres.wholphin.services.ServerReportService
import com.github.damontecres.wholphin.services.deleteItem
import com.github.damontecres.wholphin.ui.AspectRatios
import com.github.damontecres.wholphin.ui.SlimItemFields
import com.github.damontecres.wholphin.ui.components.CollectionFolderState
import com.github.damontecres.wholphin.ui.components.CollectionFolderViewActions
import com.github.damontecres.wholphin.ui.components.ContextMenuProvider
import com.github.damontecres.wholphin.ui.components.ViewOptionImageType
import com.github.damontecres.wholphin.ui.components.ViewOptions
import com.github.damontecres.wholphin.ui.components.ViewOptionsPoster
import com.github.damontecres.wholphin.ui.components.ViewOptionsType
import com.github.damontecres.wholphin.ui.components.isKidOrUnknown
import com.github.damontecres.wholphin.ui.data.SortAndDirection
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.main.settings.Library
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.nav.NavDrawerItem
import com.github.damontecres.wholphin.ui.showToast
import com.github.damontecres.wholphin.util.ApiRequestPager
import com.github.damontecres.wholphin.util.BlockingList
import com.github.damontecres.wholphin.util.DataLoadingState
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.RequestPager
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.successValue
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlin.math.roundToInt

/**
 * WeaselPlex's Watchlist page: every title the member has added, in one grid that the
 * ALL / MOVIES / SHOWS buttons narrow, like a Streaming collection.
 *
 * The chosen button is stored as the filter's `includeItemTypes`, so it is remembered
 * along with the sort.
 */
@HiltViewModel
class WatchlistViewModel
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val api: ApiClient,
        private val navigationManager: NavigationManager,
        private val serverRepository: ServerRepository,
        private val libraryDisplayInfoCache: LibraryDisplayInfoCache,
        private val favoriteWatchManager: FavoriteWatchManager,
        private val backdropService: BackdropService,
        private val mediaManagementService: MediaManagementService,
        private val serverReportService: ServerReportService,
        private val filterOptionCache: FilterOptionCache,
        private val homeSettingsService: HomeSettingsService,
        private val navDrawerService: NavDrawerService,
        private val kidContentGuard: KidContentGuard,
    ) : ViewModel(),
        ContextMenuProvider,
        CollectionFolderViewActions {
        private val _state = MutableStateFlow(CollectionFolderState(viewOptions = ViewOptionsPoster))
        val state: StateFlow<CollectionFolderState> = _state

        private val _libraries = MutableStateFlow(navDrawerService.state.value.allLibraries)
        val libraries: StateFlow<List<Library>> = _libraries

        private val resolvedLibraryMap = ConcurrentHashMap<UUID, UUID>()
        private val _resolvedLibraries = MutableStateFlow<Map<UUID, UUID>>(emptyMap())
        val resolvedLibraries: StateFlow<Map<UUID, UUID>> = _resolvedLibraries

        private val epoch = serverRepository.sessionEpoch.value
        private val owner = serverRepository.currentUser
        private var loaded = false
        private var fetchJob: Job? = null
        private var resolveJob: Job? = null
        private var lastLoadedFreshness: Long = Long.MIN_VALUE
        private var lastLoadedAtMs: Long = 0L

        @VisibleForTesting
        internal var nowMs: () -> Long = System::currentTimeMillis

        private val currentSession: Boolean
            get() {
                if (epoch != serverRepository.sessionEpoch.value || owner == null) return false
                val user = serverRepository.currentUser ?: return false
                return owner.id == user.id &&
                    owner.serverId == user.serverId &&
                    owner.rowId == user.rowId &&
                    owner.policyState == user.policyState &&
                    owner.maxParentalRating == user.maxParentalRating
            }

        /** Whether this Watchlist instance is safe and ready for NavHost drawer retention (adults only). */
        fun canReuseFromMenu(): Boolean {
            if (!PerfFeatures.navigation || !currentSession || !loaded) return false
            if (state.value.items !is DataLoadingState.Success) return false
            val user = serverRepository.currentUser ?: return false
            if (isKidOrUnknown(user) || user.policyState != PolicyState.ADULT || user.maxParentalRating != null ||
                user.accessToken.isNullOrBlank() || owner?.accessToken != user.accessToken ||
                serverRepository.currentServer?.id != user.serverId || serverRepository.currentUserDto?.id != user.id
            ) {
                return false
            }
            return SavedHome.permitsSnapshot(serverRepository.currentUserDto?.policy)
        }

        /** Whether the currently loaded Watchlist is still fresh for this adult session and unchanged [HomeFreshness]. */
        fun isFreshForCurrentSession(): Boolean {
            if (!loaded || !currentSession) return false
            val shown = state.value
            // While a button's titles load, the last button's stay on screen: leaving then mustn't count them as fresh
            if (shown.items !is DataLoadingState.Success || shown.backgroundLoading != LoadingState.Success) return false
            val user = serverRepository.currentUser ?: return false
            if (isKidOrUnknown(user) || user.policyState != PolicyState.ADULT || user.maxParentalRating != null) {
                return false
            }
            return lastLoadedFreshness == HomeFreshness.mark() &&
                nowMs() - lastLoadedAtMs in 0 until WATCHLIST_CACHE_TTL_MS
        }

        /** The library lookup goes on: a page that comes back still fresh doesn't ask for its colours again */
        fun pauseOffStack() {
            fetchJob?.cancel()
        }

        /**
         * The page is on screen: load it, or show the kept titles at once and ask quietly for changes made on another
         * device, which [HomeFreshness] can't know about.
         */
        fun onShown() {
            if (!isFreshForCurrentSession()) refresh()
            if (isFreshForCurrentSession()) checkForChanges()
        }

        /** No spinner, and a failure keeps the titles shown. Pressing a button or leaving the page ends the check. */
        private fun checkForChanges() {
            if (fetchJob?.isActive == true || nowMs() - lastLoadedAtMs in 0 until CHECK_EVERY_MS) return
            val shown = pager ?: return
            val current = state.value
            val freshness = lastLoadedFreshness
            fetchJob =
                viewModelScope.launchIO {
                    try {
                        val wasEmpty = shown.isEmpty()
                        if (!shown.refreshLoaded() || !isFreshForCurrentSession()) return@launchIO
                        if (wasEmpty != shown.isEmpty()) {
                            // The page's buttons depend on whether there are titles, so bind it anew
                            fetch(current.sortAndDirection, current.filter, current.viewOptions, inPlace = true)
                            return@launchIO
                        }
                        lastLoadedAtMs = nowMs()
                        saveToCache(shown, current.sortAndDirection, current.filter, current.viewOptions, freshness)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.w(ex, "Couldn't check the Watchlist for changes")
                    }
                }
        }

        override fun stampDestination(destination: Destination): Boolean {
            if (isKidOrUnknown(serverRepository.currentUser)) return false
            val currentEpoch = serverRepository.sessionEpoch.value
            val userId = serverRepository.currentUser?.id
            return when (destination) {
                is Destination.MediaItem -> {
                    destination.stampOpening(currentEpoch, userId)
                    true
                }

                is Destination.SeriesOverview -> {
                    destination.stampOpening(currentEpoch, userId)
                    true
                }

                else -> {
                    false
                }
            }
        }

        fun stamped(destination: Destination): Destination = destination.also(::stampDestination)

        /**
         * Synchronously restores a warm adult Watchlist cache entry before the fragment starts
         * collecting, avoiding an initial loading spinner flash. Returns true if restored.
         */
        fun restoreFromCacheSync(): Boolean {
            if (loaded || !currentSession) return false
            val user = serverRepository.currentUser ?: return false
            val cachedInfo = libraryDisplayInfoCache.getCached(user, DISPLAY_ID)
            val restored =
                if (cachedInfo != null) {
                    tryRestoreAdultCacheSync(
                        sortAndDirection = cachedInfo.sortAndDirection,
                        filter = cachedInfo.filter,
                        viewOptions = cachedInfo.viewOptions ?: ViewOptionsPoster,
                        requireConfirmedDefault = false,
                    )
                } else {
                    tryRestoreAdultCacheSync(
                        sortAndDirection = SortAndDirection.DEFAULT,
                        filter = GetItemsFilter(),
                        viewOptions = ViewOptionsPoster,
                        requireConfirmedDefault = true,
                    )
                }
            if (restored) loaded = true
            return restored
        }

        /**
         * Loads the Watchlist the first time, then reloads it in place each time the page comes
         * back, so a title added or removed on its details page is reflected on return.
         */
        fun refresh() {
            if (!loaded) {
                loaded = true
                val user = serverRepository.currentUser
                val cachedInfo = user?.let { libraryDisplayInfoCache.getCached(it, DISPLAY_ID) }
                if (cachedInfo != null) {
                    val sort = cachedInfo.sortAndDirection
                    val filter = cachedInfo.filter
                    val viewOptions = cachedInfo.viewOptions ?: ViewOptionsPoster
                    if (tryRestoreAdultCacheSync(sort, filter, viewOptions, requireConfirmedDefault = false)) {
                        if (!isFreshForCurrentSession()) {
                            launchFetch(inPlace = true) { Triple(sort, filter, viewOptions) }
                        }
                        return
                    }
                    launchFetch(inPlace = false) { Triple(sort, filter, viewOptions) }
                    return
                }
                if (tryRestoreAdultCacheSync(
                        sortAndDirection = SortAndDirection.DEFAULT,
                        filter = GetItemsFilter(),
                        viewOptions = ViewOptionsPoster,
                        requireConfirmedDefault = true,
                    )
                ) {
                    if (!isFreshForCurrentSession()) {
                        launchFetch(inPlace = true) {
                            Triple(SortAndDirection.DEFAULT, GetItemsFilter(), ViewOptionsPoster)
                        }
                    }
                    return
                }
                launchFetch(inPlace = false) {
                    val saved =
                        serverRepository.currentUser?.let { libraryDisplayInfoCache.getItem(it, DISPLAY_ID) }
                    Triple(
                        saved?.sortAndDirection ?: SortAndDirection.DEFAULT,
                        saved?.filter ?: GetItemsFilter(),
                        saved?.viewOptions ?: ViewOptionsPoster,
                    )
                }
            } else {
                val current = state.value
                launchFetch(inPlace = true) {
                    Triple(current.sortAndDirection, current.filter, current.viewOptions)
                }
            }
        }

        private fun adultCacheKeySync(
            filter: GetItemsFilter,
            sortAndDirection: SortAndDirection,
            freshness: Long,
            viewOptions: ViewOptions,
        ): WatchlistCacheKey? {
            if (!PerfFeatures.navigation || !currentSession) return null
            val user = serverRepository.currentUser ?: return null
            val server = serverRepository.currentServer ?: return null
            val dto = serverRepository.currentUserDto ?: return null
            if (isKidOrUnknown(user) || user.policyState != PolicyState.ADULT || user.maxParentalRating != null ||
                user.accessToken.isNullOrBlank() || server.id != user.serverId || dto.id != user.id ||
                !SavedHome.permitsSnapshot(dto.policy)
            ) {
                return null
            }
            return WatchlistCacheKey(
                epoch = epoch,
                serverId = server.id,
                userId = user.id,
                filter = filter,
                sort = sortAndDirection,
                freshness = freshness,
                fullDetails = needsFullDetails(viewOptions),
            )
        }

        private fun tryRestoreAdultCacheSync(
            sortAndDirection: SortAndDirection,
            filter: GetItemsFilter,
            viewOptions: ViewOptions,
            requireConfirmedDefault: Boolean,
        ): Boolean {
            val freshness = HomeFreshness.mark()
            val key = adultCacheKeySync(filter, sortAndDirection, freshness, viewOptions) ?: return false
            val cached = watchlistCache[key] ?: return false
            if (requireConfirmedDefault && !cached.confirmedDefaultDisplayInfo) return false
            if (nowMs() - cached.savedAtMs !in 0 until WATCHLIST_CACHE_SWR_MS) {
                watchlistCache.remove(key, cached)
                return false
            }
            restoreCachedWatchlist(cached, sortAndDirection, filter, viewOptions, freshness)
            PerfTrace.stage("watchlist_cache_hit")
            return true
        }

        private fun restoreCachedWatchlist(
            cached: CachedWatchlist,
            sortAndDirection: SortAndDirection,
            filter: GetItemsFilter,
            viewOptions: ViewOptions,
            freshness: Long,
        ) {
            val userId = serverRepository.currentUserDto?.id
            if (cached.libraries.isNotEmpty()) _libraries.value = cached.libraries
            if (cached.resolvedLibraries.isNotEmpty()) {
                resolvedLibraryMap.putAll(cached.resolvedLibraries)
                _resolvedLibraries.value = HashMap(resolvedLibraryMap)
            }
            val pager =
                ApiRequestPager(
                    api,
                    createRequest(filter, sortAndDirection, viewOptions),
                    GetItemsRequestHandler,
                    viewModelScope,
                    pageSize = PAGE_SIZE,
                    useSeriesForPrimary = true,
                    transformItems = { page -> applyKnownAndScheduleResolve(page, userId) },
                ).apply { restore(cached.window) }
            val page0 = cached.window.pages[0].orEmpty()
            if (userId != null && page0.isNotEmpty()) {
                val unresolved = page0.filter { it.libraryId == null && !resolvedLibraryMap.containsKey(it.id) }
                if (unresolved.isNotEmpty()) {
                    scheduleResolveLibraries(unresolved, userId)
                }
            }
            lastLoadedFreshness = freshness
            lastLoadedAtMs = cached.savedAtMs
            _state.value =
                CollectionFolderState(
                    item = DataLoadingState.Success(null),
                    items = DataLoadingState.Success(pager),
                    backgroundLoading = LoadingState.Success,
                    sortAndDirection = sortAndDirection,
                    filter = filter,
                    viewOptions = viewOptions,
                )
        }

        private fun invalidateAdultCacheForUser() {
            val user = serverRepository.currentUser ?: return
            evictUserCache(user.serverId, user.id)
        }

        private fun applyKnownAndScheduleResolve(
            page: List<BaseItem>,
            userId: UUID?,
        ): List<BaseItem> {
            val mapped =
                page.map { item ->
                    if (item.libraryId != null) {
                        item
                    } else {
                        resolvedLibraryMap[item.id]?.let { libId -> item.copy(libraryId = libId) } ?: item
                    }
                }
            if (userId != null) {
                val unresolved = mapped.filter { it.libraryId == null }
                if (unresolved.isNotEmpty()) {
                    scheduleResolveLibraries(unresolved, userId)
                }
            }
            return mapped
        }

        private fun scheduleResolveLibraries(
            unresolved: List<BaseItem>,
            userId: UUID,
        ) {
            val previous = resolveJob
            resolveJob =
                viewModelScope.launchIO {
                    try {
                        previous?.join()
                        if (epoch != serverRepository.sessionEpoch.value) return@launchIO
                        val libs =
                            _libraries.value
                                .ifEmpty { navDrawerService.state.value.allLibraries }
                                .ifEmpty { navDrawerService.getAllUserLibraries(userId) }
                        if (libs.isNotEmpty() && _libraries.value.isEmpty()) {
                            _libraries.value = libs
                        }
                        if (libs.isEmpty()) return@launchIO
                        val stillUnresolved = unresolved.filter { !resolvedLibraryMap.containsKey(it.id) }
                        if (stillUnresolved.isEmpty()) return@launchIO
                        val resolved = homeSettingsService.resolveItemLibraries(stillUnresolved, userId, libs)
                        var added = false
                        for (item in resolved) {
                            val libId = item.libraryId
                            if (libId != null && resolvedLibraryMap.put(item.id, libId) != libId) {
                                added = true
                            }
                        }
                        if (added && epoch == serverRepository.sessionEpoch.value) {
                            val snapshot = HashMap(resolvedLibraryMap)
                            _resolvedLibraries.value = snapshot
                            // Update cached adult entry with resolved library IDs if present
                            val current = state.value
                            val key =
                                adultCacheKeySync(
                                    current.filter,
                                    current.sortAndDirection,
                                    lastLoadedFreshness,
                                    current.viewOptions,
                                )
                            if (key != null) {
                                watchlistCache[key]?.let { existing ->
                                    watchlistCache[key] =
                                        CachedWatchlist(
                                            window = existing.window,
                                            libraries = libs,
                                            resolvedLibraries = snapshot,
                                            savedAtMs = existing.savedAtMs,
                                            confirmedDefaultDisplayInfo = existing.confirmedDefaultDisplayInfo,
                                        )
                                }
                            }
                        }
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.w(ex, "Deferred Watchlist library resolution failed")
                    }
                }
        }

        /**
         * Only the newest fetch may write results, so switching buttons quickly can't leave the
         * grid showing an older selection.
         */
        private fun launchFetch(
            inPlace: Boolean,
            params: suspend () -> Triple<SortAndDirection, GetItemsFilter, ViewOptions>,
        ) {
            fetchJob?.cancel()
            fetchJob =
                viewModelScope.launchIO {
                    val (sort, filter, viewOptions) = params()
                    fetch(sort, filter, viewOptions, inPlace)
                }
        }

        /**
         * @param inPlace keep showing the current titles until the new ones arrive, which keeps
         * D-pad focus on the button or sort that was just pressed
         */
        @VisibleForTesting
        internal suspend fun fetch(
            sortAndDirection: SortAndDirection,
            filter: GetItemsFilter,
            viewOptions: ViewOptions,
            inPlace: Boolean,
        ) {
            val freshness = HomeFreshness.mark()
            val cacheKey =
                if (!inPlace) {
                    adultCacheKeySync(filter, sortAndDirection, freshness, viewOptions)
                        ?.takeIf { kidContentGuard.currentPolicy() == null }
                } else {
                    null
                }
            var effectiveInPlace = inPlace
            if (cacheKey != null) {
                val cached = watchlistCache[cacheKey]
                val ageMs = cached?.let { nowMs() - it.savedAtMs }
                if (cached != null && ageMs != null && ageMs in 0 until WATCHLIST_CACHE_SWR_MS) {
                    restoreCachedWatchlist(cached, sortAndDirection, filter, viewOptions, freshness)
                    if (ageMs < WATCHLIST_CACHE_TTL_MS) return
                    effectiveInPlace = true
                } else {
                    if (cached != null) watchlistCache.remove(cacheKey, cached)
                    val pending = inFlightPrewarm[cacheKey]
                    if (pending != null && pending.isActive) {
                        _state.update {
                            it.copy(
                                item = DataLoadingState.Success(null),
                                items = DataLoadingState.Loading,
                                backgroundLoading = LoadingState.Loading,
                                sortAndDirection = sortAndDirection,
                                filter = filter,
                                viewOptions = viewOptions,
                            )
                        }
                        val prewarmed =
                            try {
                                pending.await()
                            } catch (ex: CancellationException) {
                                currentCoroutineContext().ensureActive()
                                null
                            } catch (ex: Exception) {
                                Timber.d(ex, "In-flight Watchlist prewarm await failed")
                                null
                            }
                        if (prewarmed != null && currentSession &&
                            HomeFreshness.mark() == freshness && kidContentGuard.currentPolicy() == null
                        ) {
                            restoreCachedWatchlist(prewarmed, sortAndDirection, filter, viewOptions, freshness)
                            return
                        }
                    }
                }
            }

            _state.update {
                it.copy(
                    item = DataLoadingState.Success(null),
                    items =
                        if (effectiveInPlace && it.items is DataLoadingState.Success) it.items else DataLoadingState.Loading,
                    backgroundLoading = LoadingState.Loading,
                    sortAndDirection = sortAndDirection,
                    filter = filter,
                    viewOptions = viewOptions,
                )
            }
            val items =
                try {
                    val user = serverRepository.currentUserDto
                    val knownLibraries =
                        _libraries.value
                            .ifEmpty { navDrawerService.state.value.allLibraries }
                    if (knownLibraries.isNotEmpty() && _libraries.value.isEmpty()) {
                        _libraries.value = knownLibraries
                    }
                    val pager =
                        ApiRequestPager(
                            api,
                            createRequest(filter, sortAndDirection, viewOptions),
                            GetItemsRequestHandler,
                            viewModelScope,
                            pageSize = PAGE_SIZE,
                            // Episodes show their show's poster so the grid stays uniform
                            useSeriesForPrimary = true,
                            // Return page 0 immediately; resolve missing item library IDs asynchronously in background.
                            transformItems = { page -> applyKnownAndScheduleResolve(page, user?.id) },
                        ).init()
                    lastLoadedFreshness = freshness
                    lastLoadedAtMs = nowMs()
                    saveToCache(pager, sortAndDirection, filter, viewOptions, freshness)
                    DataLoadingState.Success(pager)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.e(ex, "Error fetching the Watchlist")
                    DataLoadingState.Error(ex)
                }
            _state.update { it.copy(items = items, backgroundLoading = LoadingState.Success) }
        }

        private suspend fun saveToCache(
            pager: ApiRequestPager<*>,
            sortAndDirection: SortAndDirection,
            filter: GetItemsFilter,
            viewOptions: ViewOptions,
            freshness: Long,
        ) {
            val saveKey =
                adultCacheKeySync(filter, sortAndDirection, freshness, viewOptions)
                    ?.takeIf { kidContentGuard.currentPolicy() == null }
            if (saveKey != null) {
                val window =
                    pager.window(0)
                        ?: if (pager.size == 0) {
                            RequestPager.Window(total = 0, pages = mapOf(0 to emptyList()))
                        } else {
                            null
                        }
                if (window != null) {
                    val confirmedDefault =
                        serverRepository.currentUser?.let { libraryDisplayInfoCache.getCached(it, DISPLAY_ID) } == null &&
                            filter == GetItemsFilter() &&
                            sortAndDirection == SortAndDirection.DEFAULT &&
                            viewOptions == ViewOptionsPoster
                    putWatchlistCache(
                        saveKey,
                        CachedWatchlist(
                            window = window,
                            libraries = _libraries.value,
                            resolvedLibraries = HashMap(resolvedLibraryMap),
                            savedAtMs = lastLoadedAtMs,
                            confirmedDefaultDisplayInfo = confirmedDefault,
                        ),
                    )
                }
            }
        }

        private fun saveDisplayInfo(
            sortAndDirection: SortAndDirection,
            filter: GetItemsFilter,
            viewOptions: ViewOptions,
        ) {
            serverRepository.currentUser?.let { user ->
                libraryDisplayInfoCache.saveItemDebounced(
                    LibraryDisplayInfo(
                        userId = user.rowId,
                        itemId = DISPLAY_ID,
                        sort = sortAndDirection.sort,
                        direction = sortAndDirection.direction,
                        filter = filter,
                        viewOptions = viewOptions,
                    ),
                )
            }
        }

        private val pager: ApiRequestPager<*>?
            get() = state.value.items.successValue as? ApiRequestPager<*>

        override fun isAdministrator(): Boolean = serverRepository.currentUserDto?.policy?.isAdministrator == true

        override fun navigateTo(destination: Destination) = navigationManager.navigateTo(destination)

        override fun canDelete(
            item: BaseItem,
            appPreferences: AppPreferences,
        ): Boolean = mediaManagementService.canDelete(item, appPreferences)

        override fun deleteItem(
            index: Int,
            item: BaseItem,
        ) {
            deleteItem(context, mediaManagementService, item) {
                invalidateAdultCacheForUser()
                viewModelScope.launchIO { pager?.refreshPagesAfter(index) }
            }
        }

        override fun setWatched(
            position: Int,
            itemId: UUID,
            played: Boolean,
        ) {
            viewModelScope.launchIO {
                favoriteWatchManager.setWatched(itemId, played)
                pager?.refreshItem(position, itemId)
            }
        }

        override fun setFavorite(
            position: Int,
            itemId: UUID,
            favorite: Boolean,
        ) {
            viewModelScope.launchIO {
                invalidateAdultCacheForUser()
                favoriteWatchManager.setFavorite(itemId, favorite)
                if (favorite) {
                    pager?.refreshItem(position, itemId)
                } else {
                    // Removed: reload from here on so the title drops out and the rest move up
                    pager?.refreshPagesAfter(position)
                }
            }
        }

        override fun sendReportFor(itemId: UUID) = serverReportService.sendMediaReportFor(itemId)

        override fun updateBackdrop(item: BaseItem) {
            viewModelScope.launchIO { backdropService.submit(item) }
        }

        override fun onSortChange(
            sortAndDirection: SortAndDirection,
            recursive: Boolean,
            filter: GetItemsFilter,
        ) {
            val viewOptions = state.value.viewOptions
            saveDisplayInfo(sortAndDirection, filter, viewOptions)
            launchFetch(inPlace = true) { Triple(sortAndDirection, filter, viewOptions) }
        }

        override fun onFilterChange(
            newFilter: GetItemsFilter,
            recursive: Boolean,
        ) {
            val current = state.value
            saveDisplayInfo(current.sortAndDirection, newFilter, current.viewOptions)
            launchFetch(inPlace = true) { Triple(current.sortAndDirection, newFilter, current.viewOptions) }
        }

        override suspend fun getFilterOptionValues(filterOption: ItemFilterBy<*>): List<FilterValueOption> =
            filterOptionCache.getFilterOptionValues(null, filterOption)

        override suspend fun positionOfLetter(letter: Char): Int? {
            val current = state.value
            return GetItemsRequestHandler.countBeforeLetter(
                api,
                createRequest(current.filter, current.sortAndDirection, current.viewOptions),
                letter,
            )
        }

        override fun saveViewOptions(viewOptions: ViewOptions) {
            val previous = state.value.viewOptions
            _state.update { it.copy(viewOptions = viewOptions) }
            val current = state.value
            saveDisplayInfo(current.sortAndDirection, current.filter, viewOptions)
            if (!viewOptions.showBackdrop) {
                viewModelScope.launchIO { backdropService.clearBackdrop() }
            }
            if (!needsFullDetails(previous) && needsFullDetails(viewOptions)) {
                launchFetch(inPlace = true) { Triple(current.sortAndDirection, current.filter, viewOptions) }
            }
        }

        override fun onClickRandom() {
            viewModelScope.launchIO {
                try {
                    @Suppress("UNCHECKED_CAST")
                    val random = (state.value.items.successValue as? BlockingList<BaseItem?>)?.randomBlocking()
                    random?.let { navigateTo(stamped(it.destination())) }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.e(ex, "Error getting a random Watchlist title")
                    showToast(context, "Error: ${ex.localizedMessage}")
                }
            }
        }

        private data class WatchlistCacheKey(
            val epoch: Long,
            val serverId: UUID,
            val userId: UUID,
            val filter: GetItemsFilter,
            val sort: SortAndDirection,
            val freshness: Long,
            val fullDetails: Boolean,
        )

        private data class PrewarmTarget(
            val epoch: Long,
            val serverId: UUID,
            val userId: UUID,
            val rowId: Int,
        )

        private class CachedWatchlist(
            val window: RequestPager.Window<BaseItem>,
            val libraries: List<Library>,
            val resolvedLibraries: Map<UUID, UUID>,
            val savedAtMs: Long,
            val confirmedDefaultDisplayInfo: Boolean = false,
        )

        companion object {
            private const val PAGE_SIZE = 30
            private const val WATCHLIST_CACHE_TTL_MS = 300_000L
            private const val CHECK_EVERY_MS = 15_000L
            private const val WATCHLIST_CACHE_SWR_MS = 900_000L
            private const val MAX_WATCHLIST_CACHE_ENTRIES = 4
            private const val PRELOAD_POSTER_COUNT = 12
            private val WatchlistGridFields =
                listOf(
                    ItemFields.SORT_NAME,
                    ItemFields.CAN_DELETE,
                    // The poster's badge for a title in more than one version
                    ItemFields.MEDIA_SOURCE_COUNT,
                )
            private val watchlistCache = ConcurrentHashMap<WatchlistCacheKey, CachedWatchlist>()
            private val inFlightPrewarm = ConcurrentHashMap<WatchlistCacheKey, Deferred<CachedWatchlist?>>()
            private val prewarmLock = Any()
            private var prewarmTarget: PrewarmTarget? = null
            private var prewarmJob: Job? = null

            /** Where the sort, button and view options are saved. */
            val DISPLAY_ID = "${NavDrawerItem.Favorites.id}_watchlist"

            /** Everything the ALL button covers. */
            val WatchlistTypes =
                listOf(
                    BaseItemKind.MOVIE,
                    BaseItemKind.SERIES,
                    BaseItemKind.SEASON,
                    BaseItemKind.EPISODE,
                    BaseItemKind.VIDEO,
                    BaseItemKind.BOX_SET,
                    BaseItemKind.MUSIC_VIDEO,
                )

            private fun needsFullDetails(viewOptions: ViewOptions): Boolean =
                viewOptions.showDetails || viewOptions.showBackdrop || viewOptions.imageType != ViewOptionImageType.PRIMARY

            private fun putWatchlistCache(
                key: WatchlistCacheKey,
                value: CachedWatchlist,
            ) {
                if (watchlistCache.size >= MAX_WATCHLIST_CACHE_ENTRIES && !watchlistCache.containsKey(key)) {
                    watchlistCache.keys.firstOrNull { it != key }?.let(watchlistCache::remove)
                }
                watchlistCache[key] = value
            }

            private fun evictUserCache(
                serverId: UUID,
                userId: UUID,
            ) {
                watchlistCache.keys.removeIf { it.serverId == serverId && it.userId == userId }
                for (key in inFlightPrewarm.keys.toList()) {
                    if (key.serverId == serverId && key.userId == userId) {
                        inFlightPrewarm.remove(key)?.cancel()
                    }
                }
            }

            private fun pruneStaleEpochs(currentEpoch: Long) {
                watchlistCache.keys.removeIf { it.epoch != currentEpoch }
                for (key in inFlightPrewarm.keys.toList()) {
                    if (key.epoch != currentEpoch) {
                        inFlightPrewarm.remove(key)?.cancel()
                    }
                }
            }

            /**
             * Post-Home adult-only background prewarm for Watchlist: fetches page 0 into [watchlistCache],
             * preloads the first [PRELOAD_POSTER_COUNT] posters into Coil's memory cache, and resolves
             * item library IDs in the background so the first Watchlist opening is near-instant.
             *
             * Strictly adult-only (never caches kid or restricted profiles), cancelled on session change,
             * and joinable via [inFlightPrewarm] if Watchlist opens while the fetch is still on the wire.
             */
            internal fun prewarmAfterHome(
                scope: CoroutineScope,
                context: Context,
                serverRepository: ServerRepository,
                libraryDisplayInfoCache: LibraryDisplayInfoCache,
                homeSettingsService: HomeSettingsService,
                imageUrlService: ImageUrlService,
                libraries: List<Library>,
                user: JellyfinUser,
                userDto: UserDto,
                epoch: Long,
                adultSession: suspend () -> Boolean,
            ): Job? {
                if (!PerfFeatures.navigation || PerfFeatures.benchmark || PerfTrace.controlServiceCache) return null
                if (isKidOrUnknown(user) || user.policyState != PolicyState.ADULT || user.maxParentalRating != null ||
                    user.accessToken.isNullOrBlank() || userDto.id != user.id || !SavedHome.permitsSnapshot(userDto.policy)
                ) {
                    evictUserCache(user.serverId, user.id)
                    synchronized(prewarmLock) {
                        prewarmJob?.cancel()
                        prewarmJob = null
                        prewarmTarget = null
                    }
                    return null
                }
                val server = serverRepository.currentServer ?: return null
                if (server.id != user.serverId) return null

                val target = PrewarmTarget(epoch, server.id, user.id, user.rowId)
                synchronized(prewarmLock) {
                    if (prewarmTarget == target && prewarmJob?.isActive == true) return prewarmJob
                    prewarmJob?.cancel()
                    prewarmTarget = target
                    val job =
                        scope.launch(WholphinDispatchers.IO) {
                            runPrewarmAfterHome(
                                context = context,
                                serverRepository = serverRepository,
                                libraryDisplayInfoCache = libraryDisplayInfoCache,
                                homeSettingsService = homeSettingsService,
                                imageUrlService = imageUrlService,
                                libraries = libraries,
                                user = user,
                                userDto = userDto,
                                serverId = server.id,
                                epoch = epoch,
                                adultSession = adultSession,
                            )
                        }
                    prewarmJob = job
                    return job
                }
            }

            private suspend fun runPrewarmAfterHome(
                context: Context,
                serverRepository: ServerRepository,
                libraryDisplayInfoCache: LibraryDisplayInfoCache,
                homeSettingsService: HomeSettingsService,
                imageUrlService: ImageUrlService,
                libraries: List<Library>,
                user: JellyfinUser,
                userDto: UserDto,
                serverId: UUID,
                epoch: Long,
                adultSession: suspend () -> Boolean,
            ) {
                suspend fun stillConfirmedAdult(): Boolean {
                    currentCoroutineContext().ensureActive()
                    if (serverRepository.sessionEpoch.value != epoch) return false
                    val cur = serverRepository.currentUser ?: return false
                    val curDto = serverRepository.currentUserDto ?: return false
                    val curServer = serverRepository.currentServer ?: return false
                    if (cur.id != user.id || cur.serverId != user.serverId || cur.rowId != user.rowId ||
                        cur.accessToken != user.accessToken || curServer.id != serverId ||
                        isKidOrUnknown(cur) || cur.policyState != PolicyState.ADULT || cur.maxParentalRating != null
                    ) {
                        return false
                    }
                    if (curDto.id != user.id || curDto.policy != userDto.policy || !SavedHome.permitsSnapshot(curDto.policy)) {
                        return false
                    }
                    return adultSession()
                }

                try {
                    pruneStaleEpochs(epoch)
                    if (!stillConfirmedAdult()) {
                        evictUserCache(serverId, user.id)
                        return
                    }
                    val saved = libraryDisplayInfoCache.getItem(user, DISPLAY_ID)
                    if (!stillConfirmedAdult()) {
                        evictUserCache(serverId, user.id)
                        return
                    }
                    val sort = saved?.sortAndDirection ?: SortAndDirection.DEFAULT
                    val filter = saved?.filter ?: GetItemsFilter()
                    val viewOptions = saved?.viewOptions ?: ViewOptionsPoster
                    val confirmedDefault = saved == null
                    val freshness = HomeFreshness.mark()
                    val key =
                        WatchlistCacheKey(
                            epoch = epoch,
                            serverId = serverId,
                            userId = user.id,
                            filter = filter,
                            sort = sort,
                            freshness = freshness,
                            fullDetails = needsFullDetails(viewOptions),
                        )

                    val existing = watchlistCache[key]
                    if (existing != null && System.currentTimeMillis() - existing.savedAtMs in 0 until WATCHLIST_CACHE_TTL_MS) {
                        preloadWatchlistPosters(context, imageUrlService, existing.window.pages[0].orEmpty(), viewOptions)
                        return
                    }

                    coroutineScope {
                        val deferred =
                            async(WholphinDispatchers.IO) {
                                try {
                                    if (!stillConfirmedAdult()) return@async null
                                    val prepared =
                                        GetItemsRequestHandler.prepare(
                                            createRequest(filter, sort, viewOptions),
                                            startIndex = 0,
                                            limit = PAGE_SIZE,
                                            enableTotalRecordCount = true,
                                        )
                                    val response = GetItemsRequestHandler.execute(serverRepository.apiClient, prepared)
                                    if (!stillConfirmedAdult()) return@async null
                                    if (KidContentGuard.removedBy(response.headers) != null) return@async null
                                    if (HomeFreshness.mark() != freshness) return@async null
                                    val page0 = response.content.items.map { BaseItem(it, useSeriesForPrimary = true) }
                                    val total = response.content.totalRecordCount.coerceAtLeast(page0.size)
                                    val window = RequestPager.Window(total = total, pages = mapOf(0 to page0))
                                    val cached =
                                        CachedWatchlist(
                                            window = window,
                                            libraries = libraries,
                                            resolvedLibraries = emptyMap(),
                                            savedAtMs = System.currentTimeMillis(),
                                            confirmedDefaultDisplayInfo = confirmedDefault,
                                        )
                                    putWatchlistCache(key, cached)
                                    cached
                                } catch (ex: CancellationException) {
                                    throw ex
                                } catch (ex: Exception) {
                                    Timber.d(ex, "Watchlist prewarm fetch skipped")
                                    null
                                }
                            }
                        inFlightPrewarm.put(key, deferred)?.cancel()
                        val cached =
                            try {
                                deferred.await()
                            } finally {
                                inFlightPrewarm.remove(key, deferred)
                            } ?: return@coroutineScope

                        if (!stillConfirmedAdult()) {
                            evictUserCache(serverId, user.id)
                            return@coroutineScope
                        }
                        val page0 = cached.window.pages[0].orEmpty()
                        if (page0.isEmpty()) return@coroutineScope

                        preloadWatchlistPosters(context, imageUrlService, page0, viewOptions)

                        if (libraries.isNotEmpty()) {
                            val unresolved = page0.filter { it.libraryId == null }
                            if (unresolved.isNotEmpty()) {
                                val resolved =
                                    runCatching { homeSettingsService.resolveItemLibraries(unresolved, user.id, libraries) }
                                        .onFailure { if (it is CancellationException) throw it }
                                        .getOrNull()
                                if (resolved != null && stillConfirmedAdult() && HomeFreshness.mark() == freshness) {
                                    val resolvedMap =
                                        resolved.mapNotNull { item -> item.libraryId?.let { item.id to it } }.toMap()
                                    if (resolvedMap.isNotEmpty()) {
                                        watchlistCache[key]?.let { current ->
                                            if (current.savedAtMs == cached.savedAtMs) {
                                                watchlistCache.replace(
                                                    key,
                                                    current,
                                                    CachedWatchlist(
                                                        window = current.window,
                                                        libraries = libraries,
                                                        resolvedLibraries = current.resolvedLibraries + resolvedMap,
                                                        savedAtMs = current.savedAtMs,
                                                        confirmedDefaultDisplayInfo = current.confirmedDefaultDisplayInfo,
                                                    ),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.d(ex, "Watchlist prewarm skipped")
                }
            }

            private fun preloadWatchlistPosters(
                context: Context,
                imageUrlService: ImageUrlService,
                cards: List<BaseItem>,
                viewOptions: ViewOptions,
            ) {
                if (cards.isEmpty() || viewOptions.type != ViewOptionsType.GRID) return
                runCatching {
                    val widthPx = resolvePosterWidthPx(context, viewOptions)
                    if (widthPx <= 0) return
                    val ratio = viewOptions.aspectRatio.ratio.coerceAtLeast(AspectRatios.MIN)
                    val heightPx = (widthPx / ratio).roundToInt()
                    if (heightPx <= 0) return
                    val imageType = viewOptions.imageType.imageType
                    val loader = SingletonImageLoader.get(context)
                    for (card in cards.take(PRELOAD_POSTER_COUNT)) {
                        val url =
                            card.imageUrlOverride
                                ?: imageUrlService.getItemImageUrl(card, imageType, fillWidth = widthPx)
                                ?: continue
                        val request =
                            ImageRequest
                                .Builder(context)
                                .data(url)
                                .size(widthPx, heightPx)
                                .build()
                        loader.enqueue(request)
                    }
                }.onFailure { Timber.v(it, "Watchlist poster preload skipped") }
            }

            private fun resolvePosterWidthPx(
                context: Context,
                viewOptions: ViewOptions,
            ): Int {
                val metrics = context.resources?.displayMetrics ?: return 0
                val screenWidth = metrics.widthPixels
                if (screenWidth <= 0) return 0
                val neon = AppTheme.isNeon
                val collapsedWidth = context.dp(if (neon) 72 else 64)
                val marginStart = collapsedWidth + context.dp(if (neon) 24 else 8)
                val marginEnd = context.dp(if (neon) 8 else 16)
                val pageWidth = screenWidth - marginStart - marginEnd
                val alphabetReserved =
                    runCatching { AlphabetPickerView.reservedWidthPx(context).roundToInt() }
                        .getOrElse { context.dp(18) }
                val gridWidth = pageWidth - context.dp(16) - alphabetReserved
                val columns = viewOptions.columns.coerceAtLeast(1)
                val spacingPx = context.dp(viewOptions.spacing)
                return ((gridWidth - spacingPx * (columns - 1)) / columns).coerceAtLeast(0)
            }

            @VisibleForTesting
            internal fun createRequest(
                filter: GetItemsFilter,
                sortAndDirection: SortAndDirection,
                viewOptions: ViewOptions = ViewOptionsPoster,
            ): GetItemsRequest {
                val fullDetails = needsFullDetails(viewOptions)
                return filter
                    .applyTo(
                        GetItemsRequest(
                            recursive = true,
                            fields = if (fullDetails) SlimItemFields else WatchlistGridFields,
                            enableImageTypes =
                                if (fullDetails) {
                                    listOf(ImageType.PRIMARY, ImageType.THUMB, ImageType.BACKDROP, ImageType.LOGO)
                                } else {
                                    listOf(ImageType.PRIMARY)
                                },
                            imageTypeLimit = 1,
                            sortBy = listOf(sortAndDirection.sort),
                            sortOrder = listOf(sortAndDirection.direction),
                        ),
                    ).copy(
                        // applyTo copies the filter's favorite value, which is unset here
                        isFavorite = true,
                        includeItemTypes =
                            filter.includeItemTypes
                                ?.filter { it in WatchlistTypes }
                                ?.takeIf { it.isNotEmpty() }
                                ?: WatchlistTypes,
                    )
            }
        }
    }
