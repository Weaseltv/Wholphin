package com.github.damontecres.wholphin.ui.components

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.LibraryDisplayInfoDao
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.filter.DefaultFilterOptions
import com.github.damontecres.wholphin.data.filter.FilterValueOption
import com.github.damontecres.wholphin.data.filter.ItemFilterBy
import com.github.damontecres.wholphin.data.model.ApprovedHomeLayout
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.CollectionFolderFilter
import com.github.damontecres.wholphin.data.model.GetItemsFilter
import com.github.damontecres.wholphin.data.model.GetItemsFilterOverride
import com.github.damontecres.wholphin.data.model.HomeCardAppearance
import com.github.damontecres.wholphin.data.model.HomeRowViewOptions
import com.github.damontecres.wholphin.data.model.LibraryDisplayInfo
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.kids.isStaleSession
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.BackdropService
import com.github.damontecres.wholphin.services.CollectionGroups
import com.github.damontecres.wholphin.services.FavoriteWatchManager
import com.github.damontecres.wholphin.services.FilterOptionCache
import com.github.damontecres.wholphin.services.HomeFreshness
import com.github.damontecres.wholphin.services.HomeSettingsService
import com.github.damontecres.wholphin.services.MediaManagementService
import com.github.damontecres.wholphin.services.NavDrawerService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.services.ServerReportService
import com.github.damontecres.wholphin.services.StreamChoiceService
import com.github.damontecres.wholphin.services.StreamingCollections
import com.github.damontecres.wholphin.services.ThemeSongPlayer
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.services.deleteItem
import com.github.damontecres.wholphin.ui.SlimItemFields
import com.github.damontecres.wholphin.ui.data.SortAndDirection
import com.github.damontecres.wholphin.ui.equalsNotNull
import com.github.damontecres.wholphin.ui.launchDefault
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.main.settings.Library
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.showToast
import com.github.damontecres.wholphin.ui.toServerString
import com.github.damontecres.wholphin.util.ApiRequestPager
import com.github.damontecres.wholphin.util.BlockingList
import com.github.damontecres.wholphin.util.DataLoadingState
import com.github.damontecres.wholphin.util.ExceptionHandler
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import com.github.damontecres.wholphin.util.GetPersonsHandler
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.successValue
import com.google.common.cache.CacheBuilder
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.UserPolicy
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.jellyfin.sdk.model.api.request.GetPersonsRequest
import org.jellyfin.sdk.model.serializer.toUUID
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/*
 * The library page's ViewModel and state (moved out of CollectionFolderView.kt so the no-Compose UI can use them
 * without Compose, 2026-11-22). Unchanged.
 */

/** These session-bound caches never own a View, ViewModel or live pager. */
private data class FolderKey(
    val epoch: Long,
    val row: Int,
    val folder: String,
)

private data class GroupKey(
    val owner: FolderKey,
    val query: GetItemsRequest,
    val useSeries: Boolean,
)

private val savedCollections =
    CacheBuilder
        .newBuilder()
        .maximumSize(5)
        .expireAfterWrite(90, TimeUnit.SECONDS)
        .build<GroupKey, CollectionIndex>()

// Give the list its 90-second reuse window plus enough time for the initial load. The
// folder's own name and kind share the adult session key and expire independently.
private val parents =
    CacheBuilder
        .newBuilder()
        .maximumSize(12)
        .expireAfterWrite(2, TimeUnit.MINUTES)
        .build<FolderKey, BaseItem>()

/** Keep the description for details and the selected service's opening card. */
private val firstCollectionFields = listOf(ItemFields.TAGS, ItemFields.CAN_DELETE, ItemFields.OVERVIEW)
private val posterFields = firstCollectionFields - ItemFields.CAN_DELETE

// If a server returns incompatible groups, fall back to just the usual full list on later visits.
private val unsupportedGroups =
    CacheBuilder
        .newBuilder()
        .maximumSize(8)
        .expireAfterWrite(30, TimeUnit.MINUTES)
        .build<Pair<UUID, String?>, Boolean>()

private data class GridKey(
    val owner: FolderKey,
    val query: GetItemsRequest,
    val revision: Long,
)

private val grids =
    CacheBuilder
        .newBuilder()
        .maximumSize(5)
        .expireAfterWrite(25, TimeUnit.SECONDS)
        .build<GridKey, Pair<Int, com.github.damontecres.wholphin.util.RequestPager.Window<BaseItem>>>()

@HiltViewModel(assistedFactory = CollectionFolderViewModel.Factory::class)
class CollectionFolderViewModel
    @AssistedInject
    constructor(
        private val savedStateHandle: SavedStateHandle,
        private val api: ApiClient,
        @param:ApplicationContext private val context: Context,
        val serverRepository: ServerRepository,
        private val libraryDisplayInfoDao: LibraryDisplayInfoDao,
        private val favoriteWatchManager: FavoriteWatchManager,
        private val backdropService: BackdropService,
        private val navigationManager: NavigationManager,
        private val themeSongPlayer: ThemeSongPlayer,
        private val userPreferencesService: UserPreferencesService,
        private val mediaManagementService: MediaManagementService,
        val streamChoiceService: StreamChoiceService,
        val serverReportService: ServerReportService,
        private val filterOptionCache: FilterOptionCache,
        val homeSettingsService: HomeSettingsService,
        private val navDrawerService: NavDrawerService,
        @Assisted val itemId: String,
        @Assisted initialSortAndDirection: SortAndDirection?,
        @Assisted("recursive") private val recursive: Boolean,
        @Assisted private val collectionFilter: CollectionFolderFilter,
        @Assisted("useSeriesForPrimary") private val useSeriesForPrimary: Boolean,
        @Assisted defaultViewOptions: ViewOptions,
        @Assisted("manageMedia") private val manageMedia: Boolean,
    ) : ViewModel(),
        ContextMenuProvider,
        CollectionFolderViewActions {
        @AssistedFactory
        interface Factory {
            fun create(
                itemId: String,
                initialSortAndDirection: SortAndDirection?,
                @Assisted("recursive") recursive: Boolean,
                collectionFilter: CollectionFolderFilter,
                @Assisted("useSeriesForPrimary") useSeriesForPrimary: Boolean,
                defaultViewOptions: ViewOptions,
                @Assisted("manageMedia") manageMedia: Boolean,
            ): CollectionFolderViewModel
        }

        private val _state = MutableStateFlow(CollectionFolderState(viewOptions = defaultViewOptions))
        val state: StateFlow<CollectionFolderState> = _state

        private val epoch = serverRepository.sessionEpoch.value
        private val member = serverRepository.currentUser
        private val row = member?.rowId
        private val policy = member?.policyState
        private val ceiling = member?.maxParentalRating

        private fun sameSession(): Boolean {
            val user = serverRepository.currentUser
            return epoch == serverRepository.sessionEpoch.value && row == user?.rowId &&
                policy == user?.policyState && ceiling == user?.maxParentalRating
        }

        private val owner = if (row != null && policy == PolicyState.ADULT) FolderKey(epoch, row, itemId) else null

        private fun stillOwner() = owner != null && sameSession()

        private var gridKey: GridKey? = null
        private var opened = false

        // Both the delayed status pass and item actions run on IO. Apply them atomically, keeping
        // newer individual edits even when the query began before the action completed.
        private val markLock = Any()
        private val refreshedIds = mutableSetOf<UUID>()

        private var groupKey: GroupKey? = null
        private val openingAtTop =
            (savedStateHandle.get<Int>("position") ?: 0) == 0 &&
                savedStateHandle.get<UUID>("collectionId") == null
        private var openingIndex: CollectionIndex? = null

        // Start the clock and mutation check before even the speculative folder query. Neither
        // returning to the drawer nor a late status reply extends the 90-second window.
        private val openedAt = System.nanoTime()
        private var lastQueryAt = openedAt
        private val revision = HomeFreshness.mark()

        @Volatile
        private var loadJob: Job? = null
        private var verifiedLoad: Job? = null
        private var menuRefresh: Job? = null

        /** Every collection the grouped list was last shown from, so a group can be picked without a reload. */
        @Volatile
        private var collections: CollectionIndex? = null

        @Volatile
        private var displayChanged = false

        /**
         * The host checks drawer membership, policy, style and preferences on both hide and show.
         * Only this visit's successful, still-current ALL query can keep the actual grid. An adult
         * fallback from the 90-second cache still needs a new visit to retry a missed refresh.
         */
        internal fun menuState(now: Long = System.nanoTime()): CollectionFolderState? {
            if (!PerfFeatures.collections || !PerfFeatures.navigation || displayChanged ||
                now - openedAt !in 0 until TimeUnit.SECONDS.toNanos(90) || revision != HomeFreshness.mark()
            ) {
                return null
            }
            val user = serverRepository.currentUser ?: return null
            if (!stillOwner() || ceiling != null || member == null || member.id != user.id || member.serverId != user.serverId ||
                member.accessToken != user.accessToken || user.accessToken.isNullOrBlank() ||
                serverRepository.currentServer?.id != user.serverId || serverRepository.currentUserDto?.id != user.id
            ) {
                return null
            }
            synchronized(markLock) {
                val key = groupKey ?: return null
                val index = collections ?: return null
                val page = state.value
                val parent = page.item.successValue ?: return null
                if (verifiedLoad?.isCancelled != false || (verifiedLoad !== loadJob && menuRefresh !== loadJob) ||
                    parent.data.collectionType != CollectionType.BOXSETS || parent.id != itemId.toUUIDOrNull() ||
                    parents.getIfPresent(key.owner) !== parent || savedCollections.getIfPresent(key) !== index ||
                    page.items.successValue !== index.cards || index.cards.isEmpty() ||
                    page.collectionGroup != null || page.filter != GetItemsFilter() ||
                    page.sortAndDirection != SortAndDirection.DEFAULT
                ) {
                    return null
                }
                val request = createGetItemsRequest(page.sortAndDirection, recursive, page.filter, parent)
                if (key.query != groupedQuery(request, page.sortAndDirection, page.filter)) return null
                return page.takeIf { stillOwner() && revision == HomeFreshness.mark() }
            }
        }

        /**
         * A new page would bind the exact same in-memory list for 90 s. Keep the already
         * laid-out grid, but still make the regular list and status reads after 30 s.
         * Hiding a second time during those reads must not start another copy.
         */
        internal fun refreshOnDrawerReturn(now: Long = System.nanoTime()) {
            if (now - lastQueryAt < TimeUnit.SECONDS.toNanos(30)) return
            val page = menuState(now) ?: return
            val job =
                synchronized(markLock) {
                    if (loadJob?.isActive == true || state.value !== page || !sameSession()) return
                    val request = groupKey?.query ?: return
                    val index = collections ?: return
                    lastQueryAt = now
                    viewModelScope
                        .launch(WholphinDispatchers.IO, start = CoroutineStart.LAZY) {
                            PerfTrace.stage("collections_retained_refresh")
                            loadCollections(request, page.sortAndDirection, page.filter, retained = index)
                        }.also {
                            menuRefresh = it
                            loadJob = it
                        }
                }
            job.start()
        }

        /**
         * Start the full list and any eligible first group alongside the folder read. Neither can
         * appear until the parent is verified and its exact request matches. Guarded by [markLock].
         */
        private class EarlyCollections(
            val request: GetItemsRequest,
            val reply: Deferred<List<BaseItemDto>>,
            val group: GroupRead?,
            val groupReply: Deferred<List<BaseItemDto>>?,
        ) {
            fun cancel() {
                groupReply?.cancel()
                reply.cancel()
            }
        }

        private data class GroupRead(
            val query: GetItemsRequest,
            val policy: UserPolicy,
            val server: Pair<UUID, String?>,
        )

        private var earlyCollections: EarlyCollections? = null

        override fun onCleared() {
            val pager = state.value.items.successValue as? ApiRequestPager<*>
            val key = gridKey
            if (key != null && pager != null && stillOwner()) {
                pager.window(position)?.let { grids.put(key, position to it) }
            }
            super.onCleared()
        }

        var position: Int
            get() {
                val index = savedStateHandle.get<Int>("position") ?: 0
                val items = state.value.items.successValue
                return if (!PerfFeatures.collections || items == null || items is ApiRequestPager<*>) {
                    index
                } else {
                    collectionPosition(items, savedStateHandle["collectionId"], index)
                }
            }
            set(value) {
                savedStateHandle["position"] = value
                val items = state.value.items.successValue
                savedStateHandle["collectionId"] = items?.takeUnless { it is ApiRequestPager<*> }?.getOrNull(value)?.id
            }

        private val initialSort = initialSortAndDirection

        init {
            viewModelScope.launchIO {
                try {
                    val trace = PerfTrace.token()
                    val remembered = owner?.takeIf { stillOwner() }?.let { parents.getIfPresent(it) }
                    val metadata =
                        async {
                            runCatching {
                                PerfTrace.stage("folder_parent_start", trace)
                                remembered ?: itemId.toUUIDOrNull()?.let {
                                    api.userLibraryApi
                                        .getItem(it)
                                        .content
                                        .let(::BaseItem)
                                        .also { parent ->
                                            if (parent.type != BaseItemKind.BOX_SET && stillOwner()) parents.put(owner!!, parent)
                                        }
                                }
                            }.onSuccess { PerfTrace.stage("folder_parent_ready", trace) }
                        }

                    val libraryDisplayInfo =
                        serverRepository.currentUser?.let { user ->
                            val id = collectionFilter.libraryDisplayInfoIdOverride ?: itemId
                            libraryDisplayInfoDao.getItem(user, id)
                        }
                    _state.update {
                        it.copy(
                            viewOptions = libraryDisplayInfo?.viewOptions ?: defaultViewOptions,
                        )
                    }
                    // The folder request and the Collections query no longer wait for each other
                    if (remembered == null && PerfFeatures.collections) sendCollectionsEarly(libraryDisplayInfo, trace)

                    val item = metadata.await().getOrThrow()
                    if (!sameSession()) return@launchIO
                    val open = planOpen(item, libraryDisplayInfo)

                    _state.update { it.copy(item = DataLoadingState.Success(item)) }
                    if (open.useApprovedOrder) saveLibraryDisplayInfo(newFilter = open.filter, newSort = open.sortAndDirection)
                    loadResults(true, open.sortAndDirection, recursive, open.filter, useSeriesForPrimary)
                        .join()
                    // The grouped list finds the groups itself; other sorts ask for them
                    if (open.collectionsPage && state.value.items.successValue is ApiRequestPager<*> && sameSession()) {
                        loadCollectionGroups()
                    }
                    if (open.useApprovedOrder && sameSession() && state.value.items is DataLoadingState.Success) {
                        orderPreferences().edit().putBoolean(open.orderKey, true).apply()
                    }
//                    onResumePage()
                } catch (ex: Exception) {
                    Timber.e(ex, "Error during init")
                    _state.update {
                        it.copy(
                            item = DataLoadingState.Error(ex),
                        )
                    }
                } finally {
                    // Unclaimed: the folder turned out to need another query, or the page or session ended first
                    dropEarlyCollections()
                }
            }
            mediaManagementService.deletedItemFlow
                .onEach { deletedItem ->
                    refreshAfterDelete(position, deletedItem.item)
                }.catch { ex ->
                    Timber.e(ex, "Error refreshing after deleted item")
                }.launchIn(viewModelScope)
        }

        private suspend fun refreshAfterDelete(
            position: Int,
            deletedItem: BaseItem,
        ) {
            try {
                val currentItems = state.value.items.successValue
                if (currentItems != null && currentItems !is ApiRequestPager<*>) {
                    // Don't show the deleted collection again from memory
                    savedCollections.invalidateAll()
                    collections = null
                    loadResults(true, state.value.sortAndDirection, recursive, state.value.filter, useSeriesForPrimary).join()
                    return
                }
                val pager = currentItems as? ApiRequestPager<*>
                position.let {
                    Timber.v("Item deleted: position=%s, id=%s", it, itemId)
                    val item = pager?.get(it)
                    // Exact item deleted (eg a movie) or deleted item was within the series
                    if (item?.id == deletedItem.id ||
                        equalsNotNull(item?.data?.id, deletedItem.data.seriesId)
                    ) {
                        pager?.refreshPagesAfter(position)
                    }
                }
            } catch (ex: Exception) {
                Timber.e(ex, "Error refreshing after deleted item %s", itemId)
                if (!ex.isStaleSession()) showToast(context, "Error refreshing after item deleted")
            }
        }

        private fun saveLibraryDisplayInfo(
            newFilter: GetItemsFilter = state.value.filter,
            newSort: SortAndDirection = state.value.sortAndDirection,
            viewOptions: ViewOptions? = state.value.viewOptions,
        ) {
            if (collectionFilter.useSavedLibraryDisplayInfo) {
                serverRepository.currentUser?.let { user ->
                    viewModelScope.launchIO {
                        val libraryDisplayInfo =
                            LibraryDisplayInfo(
                                userId = user.rowId,
                                itemId = collectionFilter.libraryDisplayInfoIdOverride ?: itemId,
                                sort = newSort.sort,
                                direction = newSort.direction,
                                filter = newFilter,
                                viewOptions = viewOptions,
                            )
                        libraryDisplayInfoDao.saveItem(libraryDisplayInfo)
                    }
                }
            }
        }

        override fun saveViewOptions(viewOptions: ViewOptions) {
            displayChanged = true
            position = 0
            _state.update { it.copy(viewOptions = viewOptions) }
            viewModelScope.launch(ExceptionHandler() + WholphinDispatchers.IO) {
                saveLibraryDisplayInfo(viewOptions = viewOptions)
                if (!viewOptions.showBackdrop) {
                    backdropService.clearBackdrop()
                }
            }
        }

        override fun onClickRandom() {
            if (state.value.openingGroup) return
            viewModelScope.launchIO {
                try {
                    val random =
                        (state.value.items.successValue as? BlockingList<BaseItem?>)?.randomBlocking()
                    Timber.d("Got random item: %s", random?.id)
                    random?.destination()?.let {
                        navigateTo(random.destination())
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.e(ex, "Error getting random")
                    if (!ex.isStaleSession()) showToast(context, "Error: ${ex.localizedMessage}}")
                }
            }
        }

        override fun onFilterChange(
            newFilter: GetItemsFilter,
            recursive: Boolean,
        ) {
            Timber.v("onFilterChange: filter=%s", newFilter)
            saveLibraryDisplayInfo(newFilter)
            loadResults(
                false,
                state.value.sortAndDirection,
                recursive,
                newFilter,
                useSeriesForPrimary,
            )
        }

        override fun onSortChange(
            sortAndDirection: SortAndDirection,
            recursive: Boolean,
            filter: GetItemsFilter,
        ) {
            Timber.v(
                "onSortChange: sort=%s, recursive=%s, filter=%s",
                sortAndDirection,
                recursive,
                filter,
            )
            saveLibraryDisplayInfo(filter, sortAndDirection)
            loadResults(true, sortAndDirection, recursive, filter, useSeriesForPrimary)
        }

        override fun onCollectionGroupChange(group: String?) {
            if (state.value.openingGroup) return
            displayChanged = true
            position = 0
            savedStateHandle.remove<UUID>("collectionId")
            // The grouped list has every collection, so a group is picked from it without a reload. Kid content rules
            // (review round 6): a kid or unknown session fetches fresh through the rules on every group pick
            synchronized(markLock) {
                val kept = if (stillOwner()) collections else null
                if (kept != null) {
                    showCollections(kept) { group }
                    return
                }
            }
            _state.update { it.copy(collectionGroup = group, items = DataLoadingState.Loading) }
            loadResults(true, state.value.sortAndDirection, recursive, state.value.filter, useSeriesForPrimary)
        }

        /** Every collection's tags, to find which groups the member has collections in. */
        private suspend fun loadCollectionGroups() {
            try {
                val request =
                    createGetItemsRequest(SortAndDirection.DEFAULT, recursive, collectionFilter.filter).copy(
                        tags = null,
                        fields = listOf(ItemFields.TAGS),
                        enableImages = false,
                        enableImageTypes = null,
                        enableUserData = false,
                        enableTotalRecordCount = false,
                    )
                val groups = CollectionGroups.groups(GetItemsRequestHandler.execute(api, request).content.items)
                if (sameSession()) _state.update { it.copy(collectionGroups = groups) }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Couldn't load the collection groups")
            }
        }

        /** How the page opens on [parent]: the same answer for the session's library list and the server's folder. */
        private class OpenPlan(
            val collectionsPage: Boolean,
            val useApprovedOrder: Boolean,
            val orderKey: String,
            val sortAndDirection: SortAndDirection,
            val filter: GetItemsFilter,
        )

        private fun orderPreferences() = context.getSharedPreferences("collections_display_order", Context.MODE_PRIVATE)

        private fun planOpen(
            parent: BaseItem?,
            libraryDisplayInfo: LibraryDisplayInfo?,
        ): OpenPlan {
            val collectionsPage =
                BuildConfig.FLAVOR == "weaselfin" &&
                    (
                        parent?.data?.collectionType == CollectionType.BOXSETS ||
                            collectionFilter.filter.includeItemTypes == listOf(BaseItemKind.BOX_SET)
                    )
            val orderKey =
                "explicit_order_v2_${serverRepository.currentUser?.rowId}_" +
                    "${collectionFilter.libraryDisplayInfoIdOverride ?: itemId}"
            val useApprovedOrder = collectionsPage && !orderPreferences().getBoolean(orderKey, false)
            val sortAndDirection =
                if (useApprovedOrder) {
                    SortAndDirection.DEFAULT
                } else {
                    if (collectionFilter.useSavedLibraryDisplayInfo) {
                        libraryDisplayInfo?.sortAndDirection
                    } else {
                        null
                    } ?: initialSort ?: SortAndDirection.DEFAULT
                }
            val filter =
                if (collectionFilter.useSavedLibraryDisplayInfo && libraryDisplayInfo?.filter != null) {
                    collectionFilter.filter.merge(libraryDisplayInfo.filter)
                } else {
                    collectionFilter.filter
                }
            return OpenPlan(collectionsPage, useApprovedOrder, orderKey, sortAndDirection, filter)
        }

        /** This session's server-listed library with [itemId], as the drawer read it, without its details. */
        private fun hintedParent(): BaseItem? {
            val id = itemId.toUUIDOrNull() ?: return null
            val library =
                navDrawerService.state.value.allLibraries
                    .firstOrNull { it.itemId == id } ?: return null
            // The drawer stores a folder with no kind as UNKNOWN, which the folder's own details would not repeat
            if (library.collectionType == CollectionType.UNKNOWN) return null
            return BaseItem(
                BaseItemDto(id = id, type = library.type, name = library.name, collectionType = library.collectionType),
                useSeriesForPrimary,
            )
        }

        private fun sendCollectionsEarly(
            libraryDisplayInfo: LibraryDisplayInfo?,
            trace: Long?,
        ) {
            if (serverRepository.currentUser == null || !sameSession()) return
            val parent = hintedParent() ?: return
            val open = planOpen(parent, libraryDisplayInfo)
            val all =
                groupedQuery(
                    createGetItemsRequest(open.sortAndDirection, recursive, open.filter, parent),
                    open.sortAndDirection,
                    open.filter,
                ) ?: return
            val request = all.copy(enableUserData = false)
            val group =
                owner
                    ?.takeIf { savedCollections.getIfPresent(GroupKey(it, all, useSeriesForPrimary)) == null }
                    ?.let { firstGroupRead(request, open.sortAndDirection, open.filter) }
            PerfTrace.stage("collections_early_start", trace)
            val groupReply =
                group?.let {
                    viewModelScope.async(WholphinDispatchers.IO) {
                        PerfTrace.stage("collections_group_start", trace)
                        GetItemsRequestHandler.execute(api, it.query).content.items.also {
                            PerfTrace.stage("collections_group_received", trace)
                        }
                    }
                }
            val reply =
                viewModelScope.async(WholphinDispatchers.IO) {
                    GetItemsRequestHandler.execute(api, request).content.items.also {
                        // The parent may still be loading. Record the actual end of the SDK read.
                        PerfTrace.stage("collections_early_ready", trace)
                    }
                }
            synchronized(markLock) {
                earlyCollections?.cancel()
                earlyCollections = EarlyCollections(request, reply, group, groupReply)
            }
        }

        private fun claimEarlyCollections(request: GetItemsRequest): EarlyCollections? {
            synchronized(markLock) {
                val sent = earlyCollections ?: return null
                earlyCollections = null
                if (sent.request == request) return sent
                sent.cancel()
                return null
            }
        }

        private fun dropEarlyCollections() {
            synchronized(markLock) {
                earlyCollections?.cancel()
                earlyCollections = null
            }
        }

        /**
         * Every member-scoped collection in sort-name order, for the grouped list, or null when [request] isn't the
         * Collections page's grouped list (another sort, a person filter, other item kinds).
         */
        private fun groupedQuery(
            request: GetItemsRequest,
            sortAndDirection: SortAndDirection,
            filter: GetItemsFilter,
        ): GetItemsRequest? {
            val grouped =
                BuildConfig.FLAVOR == "weaselfin" && filter.override == GetItemsFilterOverride.NONE &&
                    request.includeItemTypes == listOf(BaseItemKind.BOX_SET) &&
                    sortAndDirection.sort in listOf(ItemSortBy.SORT_NAME, ItemSortBy.DEFAULT)
            if (!grouped) return null
            val directAdultFolder =
                PerfFeatures.collections && request.recursive == false && request.parentId != null && owner != null && ceiling == null
            return request.copy(
                // Drop the local shortcut, retaining the member’s explicit tag filter.
                tags = filter.tags,
                sortBy = listOf(ItemSortBy.SORT_NAME),
                sortOrder =
                    listOf(
                        if (sortAndDirection.direction == SortOrder.DESCENDING) SortOrder.DESCENDING else SortOrder.ASCENDING,
                    ),
                // The server sorts before projecting. Box sets have no playable media sources. A title count makes
                // Jellyfin resolve and check every collection's members, so it waits for the status pass.
                fields =
                    when {
                        !PerfFeatures.collections -> {
                            (request.fields.orEmpty() + ItemFields.TAGS + ItemFields.CHILD_COUNT).distinct()
                        }

                        directAdultFolder && !manageMedia -> {
                            posterFields
                        }

                        else -> {
                            firstCollectionFields
                        }
                    },
                // Grid, header, thumb fallback and backdrop use only the first image of each type.
                imageTypeLimit = if (directAdultFolder) 1 else request.imageTypeLimit,
                startIndex = null,
                limit = null,
                enableTotalRecordCount = false,
            )
        }

        private fun loadResults(
            resetState: Boolean,
            sortAndDirection: SortAndDirection,
            recursive: Boolean,
            filter: GetItemsFilter,
            useSeriesForPrimary: Boolean,
        ): Job {
            loadJob?.cancel()
            val first = !opened
            opened = true
            if (!first) {
                // Invalidate synchronously, including the debounce before a filter is applied.
                displayChanged = true
                gridKey = null
            }
            return viewModelScope
                .launch(WholphinDispatchers.IO) {
                    if (!first && !resetState) delay(110)
                    val request = createGetItemsRequest(sortAndDirection, recursive, filter)
                    val groupedCollections = groupedQuery(request, sortAndDirection, filter)
                    if (groupedCollections != null) {
                        loadCollections(groupedCollections, sortAndDirection, filter)
                        return@launch
                    }
                    dropEarlyCollections()
                    synchronized(markLock) {
                        openingIndex = null
                        collections = null
                    }
                    _state.update {
                        it.copy(
                            items = DataLoadingState.Loading,
                            openingGroup = false,
                            backgroundLoading = LoadingState.Loading,
                            sortAndDirection = sortAndDirection,
                            filter = filter,
                        )
                    }
                    try {
                        val key =
                            owner
                                ?.takeIf {
                                    stillOwner() && filter.override == GetItemsFilterOverride.NONE &&
                                        sortAndDirection.sort != ItemSortBy.RANDOM
                                }?.let { GridKey(it, request, HomeFreshness.mark()) }
                        val previous = if (first && key != null) grids.getIfPresent(key) else null
                        val newPager = createPager(sortAndDirection, recursive, filter, useSeriesForPrimary)
                        if (previous != null && stillOwner()) {
                            newPager.restore(previous.second)
                            withContext(WholphinDispatchers.Main) { position = previous.first }
                        } else {
                            newPager.init()
                            if (newPager.isNotEmpty()) newPager.getBlocking(0)
                        }
                        currentCoroutineContext().ensureActive()
                        gridKey = key
                        _state.update {
                            it.copy(
                                items = DataLoadingState.Success(newPager),
                                backgroundLoading = LoadingState.Success,
                            )
                        }
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.e(
                            ex,
                            "Exception while loading data: sort=%s, filter=%s",
                            sortAndDirection,
                            filter,
                        )
                        _state.update {
                            it.copy(
                                items = DataLoadingState.Error(ex),
                                backgroundLoading = LoadingState.Pending,
                            )
                        }
                    }
                }.also { loadJob = it }
        }

        /**
         * Collections can be one of the libraries an adult is allowed to see without granting
         * access to every other folder. In that case require the server-listed drawer entry too.
         * The entry is only a hint. Both reads still use the current viewer, parent and session.
         */
        private fun listedFolder(
            policy: UserPolicy,
            id: UUID?,
        ): Boolean =
            policy.enableAllFolders ||
                navDrawerService.state.value.allLibraries.any {
                    it.itemId == id && it.collectionType == CollectionType.BOXSETS
                }

        /**
         * Only for opening the ordinary, top-of-page ALL grid. Ask the same member and folder
         * for one subset of the normal listing. A group tag can also match a secondary tag
         * or different case, so apply the same exact first-tag rule as ALL.
         */
        private fun firstGroupRead(
            request: GetItemsRequest,
            sort: SortAndDirection,
            filter: GetItemsFilter,
            trace: Long? = null,
        ): GroupRead? {
            fun skip(stage: String): GroupRead? {
                PerfTrace.stage(stage, trace)
                return null
            }

            if (!PerfFeatures.firstGroup || displayChanged || !openingAtTop || !stillOwner() ||
                ceiling != null || request.recursive != false || request.parentId == null ||
                request.parentId != itemId.toUUIDOrNull() || request.userId != member?.id ||
                !request.tags.isNullOrEmpty() || state.value.collectionGroup != null ||
                sort != SortAndDirection.DEFAULT || filter != GetItemsFilter()
            ) {
                return skip("collections_group_other_request")
            }
            val server = serverRepository.currentServer ?: return skip("collections_group_session")
            val user = member ?: return skip("collections_group_session")
            val version = server.id to server.version
            if (server.id != user.serverId) return skip("collections_group_session")
            if (unsupportedGroups.getIfPresent(version) != null) return skip("collections_group_suppressed")
            val dto = serverRepository.currentUserDto ?: return skip("collections_group_session")
            val policy = dto.policy ?: return skip("collections_group_session")
            if (dto.id != user.id || policy.isDisabled || policy.maxParentalRating != null ||
                user.accessToken.isNullOrBlank() || user != serverRepository.currentUser
            ) {
                return skip("collections_group_session")
            }
            if (!listedFolder(policy, request.parentId)) return skip("collections_group_unlisted")
            if (!policy.enableAllFolders) PerfTrace.stage("collections_group_listed", trace)
            return GroupRead(request.copy(tags = listOf(CollectionGroups.tag(CollectionGroups.firstGroup))), policy, version)
        }

        private suspend fun openingGroup(
            read: GroupRead,
            pending: Deferred<List<BaseItemDto>>?,
            trace: Long?,
        ) {
            val name = CollectionGroups.firstGroup
            val rows =
                try {
                    pending?.await() ?: run {
                        PerfTrace.stage("collections_group_start", trace)
                        GetItemsRequestHandler.execute(api, read.query).content.items
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    // A stale session invalidates both reads. A server rejecting this optional query
                    // cannot grant access to any cards or replace the result of the full listing.
                    if (ex.isStaleSession()) throw ex
                    if (ex is InvalidStatusException && (ex.status == 400 || ex.status == 404)) {
                        unsupportedGroups.put(read.server, true)
                    }
                    PerfTrace.stage("collections_group_unavailable", trace)
                    return
                }
            currentCoroutineContext().ensureActive()
            if (!stillOwner()) return
            PerfTrace.stage("collections_group_ready", trace)
            if (rows.any { it.type != BaseItemKind.BOX_SET }) {
                unsupportedGroups.put(read.server, true)
                PerfTrace.stage("collections_group_unsupported", trace)
                return
            }
            val chosen = CollectionGroups.buckets(rows)[name].orEmpty()
            if (chosen.isEmpty() || chosen.distinctBy { it.id }.size != chosen.size) {
                PerfTrace.stage("collections_group_missing", trace)
                return
            }
            val prefix = CollectionIndex.build(mapOf(name to chosen), useSeriesForPrimary, null)
            val job = currentCoroutineContext().job
            synchronized(markLock) {
                job.ensureActive()
                if (displayChanged || !stillOwner() || !listedFolder(read.policy, read.query.parentId) ||
                    state.value.items !is DataLoadingState.Loading ||
                    serverRepository.currentUser != member || serverRepository.currentUserDto?.let {
                        it.id == member?.id && it.policy == read.policy
                    } != true ||
                    revision != HomeFreshness.mark()
                ) {
                    return
                }
                showOpening(prefix)
                PerfTrace.stage("collections_group_shown", trace)
            }
            // The full request may still be on the wire. Remove an obsolete opening immediately,
            // even if the host has yet to tear down the page or the server never answers.
            serverRepository.sessionEpoch.first { it != epoch }
            discardOpening()
        }

        private fun discardOpening() {
            synchronized(markLock) {
                if (openingIndex == null) return
                openingIndex = null
                _state.update {
                    if (it.openingGroup) it.copy(items = DataLoadingState.Loading, openingGroup = false) else it
                }
            }
        }

        /** Called with markLock held. No navigation or response cache can take a partial index. */
        private fun showOpening(prefix: CollectionIndex) {
            openingIndex = prefix
            _state.update {
                it.copy(
                    items = DataLoadingState.Success(prefix.cards),
                    backgroundLoading = LoadingState.Loading,
                    collectionGroups = emptyList(),
                    collectionGroup = null,
                    openingGroup = true,
                )
            }
        }

        private suspend fun firstCards(
            request: GetItemsRequest,
            sort: SortAndDirection,
            filter: GetItemsFilter,
            offerGroup: Boolean,
            trace: Long?,
        ): List<BaseItemDto> =
            coroutineScope {
                val early = claimEarlyCollections(request)
                val whole = early?.reply
                PerfTrace.stage(if (whole != null) "collections_query_early" else "collections_query_start", trace)
                val read =
                    if (offerGroup && request.parentId ==
                        state.value.item.successValue
                            ?.id
                    ) {
                        firstGroupRead(request, sort, filter, trace)
                    } else {
                        null
                    }
                val preview =
                    if (read == null || whole?.isCompleted == true || (early?.group != null && early.group != read)) {
                        early?.groupReply?.cancel()
                        if (offerGroup) PerfTrace.stage("collections_group_skipped", trace)
                        null
                    } else {
                        launch { openingGroup(read, early?.groupReply, trace) }
                    }
                try {
                    whole?.await() ?: GetItemsRequestHandler.execute(api, request).content.items
                } finally {
                    // A late group can never replace the full grid. The scope joins both tasks.
                    preview?.cancel()
                    early?.cancel()
                }
            }

        /**
         * Every member-scoped collection in the server's sort-name order, group by group. Shown
         * straight away from memory when the page has loaded them before, then refreshed. Watched
         * and favourite marks follow in a second request: the server takes several seconds to
         * work them out for every collection, and the posters don't need to wait for them.
         */
        private suspend fun loadCollections(
            all: GetItemsRequest,
            sortAndDirection: SortAndDirection,
            filter: GetItemsFilter,
            retained: CollectionIndex? = null,
        ) {
            // Kid content rules (review round 6): a kid or unknown session never uses the saved list; every open fetches
            // fresh through the rules, and a failed fetch leaves nothing from before on screen
            if (!sameSession()) return
            val trace = PerfTrace.token()
            val key = owner?.takeIf { stillOwner() }?.let { GroupKey(it, all, useSeriesForPrimary) }
            var prior: CollectionIndex? = null
            val cached =
                retained ?: synchronized(markLock) {
                    groupKey = key
                    prior = collections
                    openingIndex = null
                    collections = null
                    refreshedIds.clear()
                    key?.let { savedCollections.getIfPresent(it) }
                }
            // Status only (marks and title counts) for cards the fresh reply lists, never a card from before
            val known = if (PerfFeatures.collections) cached ?: prior else cached
            _state.update { it.copy(sortAndDirection = sortAndDirection, filter = filter) }
            if (cached != null) {
                if (retained == null) PerfTrace.stage("collections_memory", trace)
                if (retained == null) showCollections(cached)
            } else {
                PerfTrace.stage("collections_cold", trace)
                _state.update { it.copy(items = DataLoadingState.Loading, openingGroup = false, backgroundLoading = LoadingState.Loading) }
            }
            try {
                val firstRequest = all.copy(enableUserData = false)
                val folderServer = serverRepository.currentServer?.let { it.id to it.version }
                val received = firstCards(firstRequest, sortAndDirection, filter, key != null && known == null, trace)
                currentCoroutineContext().ensureActive()
                if (!sameSession()) return
                // Stock 10.11.5 can return the library roots for a direct BoxSet query.
                // Retry only that successful but unusable response. Preserve the folder, viewer,
                // tag and sort, and accept only BoxSets even if the folder contains other kinds.
                val directFolder =
                    PerfFeatures.collections && all.recursive == false && all.parentId != null &&
                        received.any { it.type == BaseItemKind.COLLECTION_FOLDER } &&
                        received.none { it.type == BaseItemKind.BOX_SET }
                val listing = if (directFolder) all.copy(includeItemTypes = null) else all
                val fresh =
                    if (directFolder) {
                        PerfTrace.stage("collections_folder_fallback", trace)
                        GetItemsRequestHandler.execute(api, listing.copy(enableUserData = false)).content.items
                    } else {
                        received
                    }.filter { it.type == BaseItemKind.BOX_SET }
                currentCoroutineContext().ensureActive()
                if (!sameSession()) return
                PerfTrace.stage("collections_query_ready", trace)
                val buckets = CollectionGroups.buckets(fresh, PerfFeatures.collections)
                val preview = synchronized(markLock) { openingIndex }
                PerfTrace.stage("collections_grouped", trace)
                val deferredDelete = PerfFeatures.collections && ItemFields.CAN_DELETE !in listing.fields.orEmpty()
                val first = CollectionIndex.build(buckets, useSeriesForPrimary, preview ?: known, deferredDelete)
                if (preview != null) {
                    val ids = buckets[CollectionGroups.firstGroup].orEmpty().map { it.id }
                    when {
                        ids != preview.cards.map { it.id } -> {
                            PerfTrace.stage("collections_group_replaced", trace)
                            folderServer?.let { unsupportedGroups.put(it, true) }
                        }

                        preview.cards.indices.all { first.cards.getOrNull(it) === preview.cards[it] } -> {
                            PerfTrace.stage("collections_group_identical", trace)
                        }

                        else -> {
                            PerfTrace.stage("collections_group_metadata", trace)
                        }
                    }
                }
                PerfTrace.stage("collections_cards", trace)
                currentCoroutineContext().ensureActive()
                val requestJob = currentCoroutineContext()[Job]
                synchronized(markLock) {
                    requestJob?.ensureActive()
                    if (!sameSession()) return
                    val initial =
                        if (refreshedIds.isEmpty()) {
                            first
                        } else {
                            val edits =
                                (collections ?: openingIndex)
                                    ?.cards
                                    .orEmpty()
                                    .filter { it.id in refreshedIds }
                                    .associate { it.id to it.data.userData }
                            first.withMarks(edits)
                        }
                    if (key != null && stillOwner()) savedCollections.put(key, initial)
                    // Back may now hide this page without cancelling the pending marks and counts.
                    verifiedLoad = requestJob
                    if (initial !== cached) showCollections(initial)
                }
                if (fresh.isEmpty() || !sameSession()) return
                PerfTrace.stage("collections_marks_start", trace)
                // Settings may open over this page. If Delete was hidden on entry, collect its
                // server permission with the counts so enabling it later still uses a server verdict.
                val status =
                    GetItemsRequestHandler
                        .execute(
                            api,
                            listing.copy(
                                fields =
                                    when {
                                        deferredDelete -> listOf(ItemFields.CHILD_COUNT, ItemFields.CAN_DELETE)
                                        PerfFeatures.collections -> listOf(ItemFields.CHILD_COUNT)
                                        else -> null
                                    },
                                enableImages = false,
                                enableImageTypes = null,
                                imageTypeLimit = null,
                            ),
                        ).content.items
                val userData = status.associate { it.id to it.userData }
                val deletable =
                    if (deferredDelete) {
                        status.mapNotNullTo(mutableSetOf()) { dto ->
                            dto.id.takeIf { dto.type == BaseItemKind.BOX_SET && dto.canDelete == true }
                        }
                    } else {
                        null
                    }
                val counts =
                    if (PerfFeatures.collections) {
                        status.mapNotNull { dto -> dto.childCount?.let { dto.id to it } }.toMap()
                    } else {
                        emptyMap()
                    }
                currentCoroutineContext().ensureActive()
                PerfTrace.stage("collections_marks_ready", trace)
                synchronized(markLock) {
                    requestJob?.ensureActive()
                    val current = collections ?: return
                    if (!sameSession() || !current.sameQuery(first)) return
                    val marks = if (refreshedIds.isEmpty()) userData else userData - refreshedIds
                    // Remove a deleted or no longer visible collection even if it was just edited.
                    val last =
                        when {
                            current.cards.any { it.id !in userData } -> {
                                val remaining = fresh.filter { it.id in userData }
                                val grouped = CollectionGroups.buckets(remaining, PerfFeatures.collections)
                                CollectionIndex.build(grouped, useSeriesForPrimary, current).withStatus(marks, counts, deletable)
                            }

                            PerfFeatures.collections -> {
                                current.withStatus(marks, counts, deletable)
                            }

                            else -> {
                                val marked =
                                    buckets.mapValues { (_, items) ->
                                        items.map { it.copy(userData = marks[it.id] ?: it.userData) }
                                    }
                                CollectionIndex.build(marked, useSeriesForPrimary, current)
                            }
                        }
                    requestJob?.ensureActive()
                    if (last !== current && sameSession()) {
                        if (key != null && stillOwner()) savedCollections.put(key, last)
                        showCollections(last)
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                currentCoroutineContext().ensureActive()
                synchronized(markLock) {
                    verifiedLoad = null
                    openingIndex = null
                }
                Timber.e(ex, "Exception while loading collections")
                val denied =
                    generateSequence<Throwable>(ex) { it.cause }.take(8).any {
                        it is InvalidStatusException && (it.status == 401 || it.status == 403)
                    }
                if (denied || ex.isStaleSession()) {
                    owner?.let { folder ->
                        savedCollections.invalidateAll(savedCollections.asMap().keys.filter { it.owner == folder })
                        parents.invalidate(folder)
                    }
                }
                if (denied || ex.isStaleSession() || !stillOwner() || state.value.openingGroup ||
                    state.value.items !is DataLoadingState.Success
                ) {
                    collections = null
                    _state.update {
                        it.copy(
                            items = DataLoadingState.Error(ex),
                            openingGroup = false,
                            collectionGroups = emptyList(),
                            backgroundLoading = LoadingState.Pending,
                        )
                    }
                }
            } finally {
                if (!sameSession()) discardOpening()
            }
        }

        private fun showCollections(
            all: CollectionIndex,
            selection: (CollectionFolderState) -> String? = { it.collectionGroup },
        ) {
            if (!sameSession()) return
            openingIndex = null
            collections = all
            _state.update {
                val group = selection(it)?.takeIf { group -> group in all.titles }
                it.copy(
                    items = DataLoadingState.Success(all.shown(group)),
                    openingGroup = false,
                    backgroundLoading = LoadingState.Success,
                    collectionGroups = all.titles,
                    collectionGroup = group,
                )
            }
        }

        private suspend fun refreshItem(
            position: Int,
            itemId: UUID,
        ) {
            val items = state.value.items.successValue ?: return
            if (items is ApiRequestPager<*>) {
                items.refreshItem(position, itemId)
            } else {
                val updated = api.userLibraryApi.getItem(itemId).content
                synchronized(markLock) {
                    if (!sameSession()) return
                    val old = collections ?: openingIndex ?: return
                    if (updated.userData == null || old.cards.none { it.id == itemId }) return
                    refreshedIds += itemId
                    val next = old.withMarks(mapOf(itemId to updated.userData))
                    if (next !== old && old === openingIndex) {
                        showOpening(next)
                    } else if (next !== old) {
                        if (stillOwner()) groupKey?.let { savedCollections.put(it, next) }
                        showCollections(next)
                    }
                }
            }
        }

        private fun createPager(
            sortAndDirection: SortAndDirection,
            recursive: Boolean,
            filter: GetItemsFilter,
            useSeriesForPrimary: Boolean,
        ): ApiRequestPager<out Any> =
            when (filter.override) {
                GetItemsFilterOverride.NONE -> {
                    val request =
                        createGetItemsRequest(
                            sortAndDirection = sortAndDirection,
                            recursive = recursive,
                            filter = filter,
                        )
                    val newPager =
                        ApiRequestPager(
                            api,
                            request,
                            GetItemsRequestHandler,
                            viewModelScope,
                            useSeriesForPrimary = useSeriesForPrimary,
                        )
                    newPager
                }

                GetItemsFilterOverride.PERSON -> {
                    val request =
                        filter.applyTo(
                            GetPersonsRequest(
                                enableImageTypes = listOf(ImageType.PRIMARY, ImageType.THUMB),
                            ),
                        )
                    val newPager =
                        ApiRequestPager(
                            api,
                            request,
                            GetPersonsHandler,
                            viewModelScope,
                            useSeriesForPrimary = useSeriesForPrimary,
                        )
                    newPager
                }
            }

        private fun createGetItemsRequest(
            sortAndDirection: SortAndDirection,
            recursive: Boolean,
            filter: GetItemsFilter,
            // Only the folder's ID and kind shape the request
            item: BaseItem? = state.value.item.successValue,
        ): GetItemsRequest {
            val includeItemTypes =
                item
                    ?.data
                    ?.collectionType
                    ?.baseItemKinds
                    .orEmpty()
            val request =
                filter.applyTo(
                    GetItemsRequest(
                        userId = serverRepository.currentUser?.id,
                        parentId = item?.id,
                        enableImageTypes =
                            listOf(
                                ImageType.PRIMARY,
                                ImageType.THUMB,
                                ImageType.BACKDROP,
                                ImageType.LOGO,
                            ),
                        includeItemTypes = includeItemTypes,
                        recursive = recursive,
                        excludeItemIds = item?.let { listOf(item.id) },
                        sortBy =
                            buildList {
                                if (sortAndDirection.sort != ItemSortBy.DEFAULT) {
                                    add(sortAndDirection.sort)
                                    if (sortAndDirection.sort != ItemSortBy.SORT_NAME) {
                                        add(ItemSortBy.SORT_NAME)
                                    }
                                    if (item?.data?.collectionType == CollectionType.MOVIES) {
                                        add(ItemSortBy.PRODUCTION_YEAR)
                                    }
                                }
                            },
                        sortOrder =
                            buildList {
                                if (sortAndDirection.sort != ItemSortBy.DEFAULT) {
                                    add(sortAndDirection.direction)
                                    if (sortAndDirection.sort != ItemSortBy.SORT_NAME) {
                                        add(SortOrder.ASCENDING)
                                    }
                                    if (item?.data?.collectionType == CollectionType.MOVIES) {
                                        add(SortOrder.ASCENDING)
                                    }
                                }
                            },
                        // Collections show their title count on the card
                        fields =
                            if (item?.data?.collectionType == CollectionType.BOXSETS) {
                                SlimItemFields + ItemFields.CHILD_COUNT
                            } else {
                                SlimItemFields
                            },
                    ),
                    // An unset UI type filter must not erase BOX_SET from the library query:
                    // ordering selection below relies on the effective query, not just the page title.
                    overwriteIncludeTypes =
                        BuildConfig.FLAVOR != "weaselfin" ||
                            item?.data?.collectionType != CollectionType.BOXSETS || filter.includeItemTypes != null,
                )
            return state.value.collectionGroup?.let { request.copy(tags = listOf(CollectionGroups.tag(it))) } ?: request
        }

        override suspend fun getFilterOptionValues(filterOption: ItemFilterBy<*>): List<FilterValueOption> =
            filterOptionCache.getFilterOptionValues(
                itemId.toUUID(),
                filterOption,
            )

        /**
         * The count must come from the same endpoint that [createPager] pages through, otherwise
         * the index refers to a different result set and lands past the end of the list.
         */
        override suspend fun positionOfLetter(letter: Char): Int? =
            withContext(WholphinDispatchers.IO) {
                if (state.value.openingGroup) return@withContext null
                val filter = state.value.filter
                val items = state.value.items.successValue
                if (items != null && items !is ApiRequestPager<*>) {
                    return@withContext items
                        .indexOfFirst {
                            it?.name?.trim()?.startsWith(letter.toString(), ignoreCase = true) == true
                        }.takeIf { it >= 0 }
                }
                when (filter.override) {
                    // GetPersonsRequest has no nameLessThan or startIndex, so /Persons cannot be
                    // counted up to a letter at all
                    GetItemsFilterOverride.PERSON -> {
                        null
                    }

                    GetItemsFilterOverride.NONE -> {
                        GetItemsRequestHandler.countBeforeLetter(
                            api = api,
                            letter = letter,
                            request =
                                createGetItemsRequest(
                                    sortAndDirection = state.value.sortAndDirection,
                                    recursive = recursive,
                                    filter = filter,
                                ),
                        )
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
                refreshItem(position, itemId)
            }
        }

        override fun setFavorite(
            position: Int,
            itemId: UUID,
            favorite: Boolean,
        ) {
            viewModelScope.launch(ExceptionHandler() + WholphinDispatchers.IO) {
                favoriteWatchManager.setFavorite(itemId, favorite)
                refreshItem(position, itemId)
            }
        }

        override fun updateBackdrop(item: BaseItem) {
            viewModelScope.launchIO {
                backdropService.submit(item)
            }
        }

        override fun navigateTo(destination: Destination) {
            release()
            navigationManager.navigateTo(destination)
        }

        fun release() {
            themeSongPlayer.stop()
        }

        fun onResumePage() {
            viewModelScope.launchIO {
                state.value.item.successValue?.let {
                    Timber.v("onResumePage: %s", state.value.items::class)
                    if (it.type == BaseItemKind.BOX_SET && state.value.items !is DataLoadingState.Error) {
                        themeSongPlayer.playThemeFor(it.id)
                    }
                }
            }
        }

        override fun deleteItem(
            index: Int,
            item: BaseItem,
        ) {
            deleteItem(context, mediaManagementService, item) {
                viewModelScope.launchDefault {
                    refreshAfterDelete(index, item)
                }
            }
        }

        override fun canDelete(
            item: BaseItem,
            appPreferences: AppPreferences,
        ): Boolean = mediaManagementService.canDelete(item, appPreferences)

        override fun sendReportFor(itemId: UUID) = serverReportService.sendMediaReportFor(itemId)

        override fun isAdministrator(): Boolean = serverRepository.currentUserDto?.policy?.isAdministrator == true
    }

data class CollectionFolderState(
    val item: DataLoadingState<BaseItem?> = DataLoadingState.Loading,
    val items: DataLoadingState<List<BaseItem?>> = DataLoadingState.Loading,
    val backgroundLoading: LoadingState = LoadingState.Loading,
    val sortAndDirection: SortAndDirection = SortAndDirection.DEFAULT,
    val filter: GetItemsFilter = GetItemsFilter(),
    val viewOptions: ViewOptions,
    /** The Collections page's group shortcuts, in order; empty elsewhere. */
    val collectionGroups: List<String> = emptyList(),
    /** The group showing, or null for all collections. Not saved, so the page opens on ALL. */
    val collectionGroup: String? = null,
    /** A verified first group is visible while the rest of ALL is still loading. */
    val openingGroup: Boolean = false,
)

interface CollectionFolderViewActions {
    fun navigateTo(destination: Destination)

    fun updateBackdrop(item: BaseItem)

    fun onSortChange(
        sortAndDirection: SortAndDirection,
        recursive: Boolean,
        filter: GetItemsFilter,
    )

    fun onFilterChange(
        newFilter: GetItemsFilter,
        recursive: Boolean,
    )

    suspend fun getFilterOptionValues(filterOption: ItemFilterBy<*>): List<FilterValueOption>

    suspend fun positionOfLetter(letter: Char): Int?

    fun saveViewOptions(viewOptions: ViewOptions)

    /**
     * Navigate to a random item
     */
    fun onClickRandom()

    /** Show one of the Collections page's groups, or all collections when [group] is null. */
    fun onCollectionGroupChange(group: String?) {}
}
