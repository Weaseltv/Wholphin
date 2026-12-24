package com.github.damontecres.wholphin.ui.components

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.R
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
import com.github.damontecres.wholphin.services.LibraryDisplayInfoCache
import com.github.damontecres.wholphin.services.MediaManagementService
import com.github.damontecres.wholphin.services.NavDrawerService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.services.SavedCollections
import com.github.damontecres.wholphin.services.ServerReportService
import com.github.damontecres.wholphin.services.StreamChoiceService
import com.github.damontecres.wholphin.services.StreamingCollections
import com.github.damontecres.wholphin.services.StreamingServicesCache
import com.github.damontecres.wholphin.services.ThemeSongPlayer
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.services.deleteItem
import com.github.damontecres.wholphin.ui.DEFAULT_PAGE_SIZE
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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

private data class CachedCollections(
    val index: CollectionIndex,
    val fetchedAtNanos: Long,
    val freshnessMark: Long,
    val statusComplete: Boolean,
)

// 30-min Stale-While-Revalidate (SWR) session-scoped cache: hits <90s are fresh; hits >=90s
// publish immediately with zero spinner and revalidate silently in the background.
private val savedCollections =
    CacheBuilder
        .newBuilder()
        .maximumSize(5)
        .expireAfterWrite(30, TimeUnit.MINUTES)
        .build<GroupKey, CachedCollections>()

// Keep adult folder metadata across the 30-min SWR window so returning never re-blocks on getItem.
private val parents =
    CacheBuilder
        .newBuilder()
        .maximumSize(12)
        .expireAfterWrite(30, TimeUnit.MINUTES)
        .build<FolderKey, BaseItem>()

/** Keep the description when details/backdrop/list are enabled; default poster grids drop OVERVIEW. */
private val firstCollectionFields = listOf(ItemFields.TAGS, ItemFields.CAN_DELETE, ItemFields.OVERVIEW)
private val posterFields = firstCollectionFields - ItemFields.CAN_DELETE
private val slimPosterFields = listOf(ItemFields.TAGS)
private val slimManageFields = listOf(ItemFields.TAGS, ItemFields.CAN_DELETE)

private const val LIBRARY_TAB_PAGE_SIZE = 36

// Small pages open quickly. Reading two ahead, and keeping about 700 titles, keeps fast scrolling off empty cards.
private const val LIBRARY_TAB_READ_AHEAD = 2
private const val LIBRARY_TAB_CACHED_PAGES = 19L
private const val VIEWPORT_MARKS_BATCH = 28
private const val VIEWPORT_MICRO_BATCH = 14
private const val MIN_EARLY_VIEWPORT_MARKS = 6
private const val MARKS_CHUNK_SIZE = 48
private const val MARKS_CONCURRENCY = 10
private const val STREAMING_MARKS_CHUNK = 6
private val FRESH_MEMORY_NANOS = TimeUnit.SECONDS.toNanos(90)
private val SKIP_REFRESH_NANOS = TimeUnit.SECONDS.toNanos(30)
private val COLLECTIONS_RECHECK_NANOS = TimeUnit.MINUTES.toNanos(5)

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
        .expireAfterWrite(90, TimeUnit.SECONDS)
        .build<GridKey, Pair<Int, com.github.damontecres.wholphin.util.RequestPager.Window<BaseItem>>>()

@HiltViewModel(assistedFactory = CollectionFolderViewModel.Factory::class)
class CollectionFolderViewModel
    @AssistedInject
    constructor(
        private val savedStateHandle: SavedStateHandle,
        private val api: ApiClient,
        @param:ApplicationContext private val context: Context,
        val serverRepository: ServerRepository,
        private val libraryDisplayInfoCache: LibraryDisplayInfoCache,
        private val savedCollectionsStore: SavedCollections,
        private val streamingServicesCache: StreamingServicesCache,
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

        // Dynamic priority queue for background chunked marks/counts (group clicks & scrolls jump ahead).
        private val marksQueueLock = Any()
        private val pendingMarkIds = LinkedHashSet<UUID>()
        private val prioritizedMarkIds = ArrayDeque<UUID>()

        private var groupKey: GroupKey? = null
        private val openingAtTop =
            (savedStateHandle.get<Int>("position") ?: 0) == 0 &&
                savedStateHandle.get<UUID>("collectionId") == null
        private var openingIndex: CollectionIndex? = null

        // Updated on every successful live verification (including refreshOnDrawerReturn) so active
        // drawer returns never hit a stale-window cliff while still expiring 90s after last verify.
        private val openedAt = System.nanoTime()
        private var validUntil = openedAt + FRESH_MEMORY_NANOS
        private var lastQueryAt = openedAt
        private val revision = HomeFreshness.mark()

        // When the list a kept library tab shows was asked for, and the change count then
        @Volatile
        private var loadedMark = revision

        @Volatile
        private var loadedAt = openedAt
        private var quietRefresh: Job? = null

        private fun noteLoaded(
            mark: Long,
            at: Long,
        ) {
            loadedMark = mark
            loadedAt = at
        }

        @Volatile
        private var loadJob: Job? = null
        private var verifiedLoad: Job? = null
        private var menuRefresh: Job? = null

        /** The picked group while the page's filter leaves it empty and ALL shows instead: it comes back with its titles */
        @Volatile
        private var emptiedGroup: String? = null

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
                now !in openedAt until validUntil || revision != HomeFreshness.mark()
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
                    parents.getIfPresent(key.owner) !== parent || savedCollections.getIfPresent(key)?.index !== index ||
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
                            loadCollections(
                                all = request,
                                sortAndDirection = page.sortAndDirection,
                                filter = page.filter,
                                retained = index,
                                refreshAtNanos = now,
                            )
                        }.also {
                            menuRefresh = it
                            loadJob = it
                        }
                }
            job.start()
        }

        /** A random list, or one of people, can't be asked for again and still line up with the cards showing. */
        private fun canRefreshInPlace(page: CollectionFolderState) =
            page.sortAndDirection.sort != ItemSortBy.RANDOM && page.filter.override == GetItemsFilterOverride.NONE

        /** Whether a library tab may be kept for its next opening from the menu, where [refreshIfStale] checks it. */
        internal fun canKeepTab(): Boolean {
            val page = state.value
            return page.items is DataLoadingState.Success && (canRefreshInPlace(page) || loadedMark == HomeFreshness.mark())
        }

        /**
         * A kept or warmed-up library tab shows again: ask for its cards once more in the background when something was
         * changed on this TV since they were read, or they are older than 30 s. The cards, focus and scroll stay, and
         * only what differs is redrawn. A failed check leaves the cards and is tried again the next time.
         */
        internal fun refreshIfStale(now: Long = System.nanoTime()) {
            val mark = HomeFreshness.mark()
            if (!stillOwner() || (mark == loadedMark && now - loadedAt < SKIP_REFRESH_NANOS)) return
            val page = state.value
            val items = page.items.successValue ?: return
            if (loadJob?.isActive == true || page.openingGroup || !canRefreshInPlace(page)) return
            if (items is ApiRequestPager<*>) {
                quietRefresh?.cancel()
                quietRefresh =
                    viewModelScope.launch(WholphinDispatchers.IO) {
                        try {
                            items.revalidate { position }
                            ensureActive()
                            if (state.value.items.successValue === items) {
                                noteLoaded(mark, now)
                                gridKey = gridKey?.copy(revision = mark)
                            }
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            Timber.w(ex, "Couldn't check the library for changes")
                            if (isAuthOrNotFound(ex) && state.value.items.successValue === items) {
                                purgeCurrentFolderCaches()
                                _state.update { it.copy(items = DataLoadingState.Error(ex)) }
                            }
                        }
                    }
                return
            }
            // The whole collections list with its marks is many requests: without a change on this TV, ask less often
            if (mark == loadedMark && now - loadedAt < COLLECTIONS_RECHECK_NANOS) return
            val job =
                synchronized(markLock) {
                    val request = groupKey?.query ?: return
                    val index = collections ?: return
                    // These edits are on the server by now, which may have newer marks for the same cards
                    refreshedIds.clear()
                    viewModelScope
                        .launch(WholphinDispatchers.IO, start = CoroutineStart.LAZY) {
                            loadCollections(
                                all = request,
                                sortAndDirection = page.sortAndDirection,
                                filter = page.filter,
                                retained = index,
                                refreshAtNanos = now,
                            )
                            if (verifiedLoad === currentCoroutineContext().job) noteLoaded(mark, now)
                        }.also { loadJob = it }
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
            viewModelScope.launch {
                serverRepository.sessionEpoch.first { it != epoch }
                dropEarlyCollections()
                loadJob?.cancel()
                discardOpening()
            }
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
                            libraryDisplayInfoCache.getCached(user, id) ?: libraryDisplayInfoCache.getItem(user, id)
                        }
                    _state.update {
                        it.copy(
                            viewOptions = libraryDisplayInfo?.viewOptions ?: defaultViewOptions,
                        )
                    }

                    val hinted = if (remembered == null && stillOwner() && ceiling == null) hintedParent() else null
                    val fastHint =
                        hinted?.takeIf {
                            (PerfFeatures.collections && it.data.collectionType == CollectionType.BOXSETS) ||
                                it.data.collectionType == CollectionType.MOVIES ||
                                it.data.collectionType == CollectionType.TVSHOWS
                        }

                    if (fastHint != null) {
                        // Adult fast path: publish the server-listed drawer library immediately and start
                        // memory/disk/query loading in parallel with getItem(parentId) validation.
                        val open = planOpen(fastHint, libraryDisplayInfo)
                        _state.update { it.copy(item = DataLoadingState.Success(fastHint)) }
                        if (open.useApprovedOrder) {
                            saveLibraryDisplayInfo(
                                newFilter = libraryDisplayInfo?.filter ?: GetItemsFilter(),
                                newSort = open.sortAndDirection,
                            )
                        }
                        val initialLoad = loadResults(true, open.sortAndDirection, recursive, open.filter, useSeriesForPrimary)

                        val verifiedResult = metadata.await()
                        if (!sameSession()) {
                            initialLoad.cancel()
                            return@launchIO
                        }
                        val verified =
                            verifiedResult.getOrElse { ex ->
                                if (isAuthOrNotFound(ex) || ex.isStaleSession() || !stillOwner()) {
                                    initialLoad.cancel()
                                    purgeCurrentFolderCaches()
                                    synchronized(markLock) {
                                        verifiedLoad = null
                                        openingIndex = null
                                        collections = null
                                    }
                                    _state.update {
                                        it.copy(
                                            item = DataLoadingState.Error(ex),
                                            items = DataLoadingState.Error(ex),
                                            openingGroup = false,
                                            collectionGroups = emptyList(),
                                            backgroundLoading = LoadingState.Pending,
                                        )
                                    }
                                    return@launchIO
                                }
                                initialLoad.join()
                                if (sameSession() && state.value.items !is DataLoadingState.Success) {
                                    _state.update { it.copy(item = DataLoadingState.Error(ex)) }
                                }
                                return@launchIO
                            }
                        val verifiedOpen = planOpen(verified, libraryDisplayInfo)
                        val parentChanged =
                            verified == null ||
                                verified.id != fastHint.id ||
                                verified.data.collectionType != fastHint.data.collectionType ||
                                verifiedOpen.collectionsPage != open.collectionsPage
                        _state.update { it.copy(item = DataLoadingState.Success(verified)) }
                        if (parentChanged) {
                            initialLoad.cancel()
                            synchronized(markLock) {
                                verifiedLoad = null
                                openingIndex = null
                                collections = null
                            }
                            if (verifiedOpen.useApprovedOrder) {
                                saveLibraryDisplayInfo(
                                    newFilter = libraryDisplayInfo?.filter ?: GetItemsFilter(),
                                    newSort = verifiedOpen.sortAndDirection,
                                )
                            }
                            loadResults(true, verifiedOpen.sortAndDirection, recursive, verifiedOpen.filter, useSeriesForPrimary)
                                .join()
                            if (verifiedOpen.collectionsPage && state.value.items.successValue is ApiRequestPager<*> && sameSession()) {
                                loadCollectionGroups()
                            }
                            if (verifiedOpen.useApprovedOrder && sameSession() && state.value.items is DataLoadingState.Success) {
                                orderPreferences().edit().putBoolean(verifiedOpen.orderKey, true).apply()
                            }
                        } else {
                            initialLoad.join()
                            if (open.collectionsPage && state.value.items.successValue is ApiRequestPager<*> && sameSession()) {
                                loadCollectionGroups()
                            }
                            if (open.useApprovedOrder && sameSession() && state.value.items is DataLoadingState.Success) {
                                orderPreferences().edit().putBoolean(open.orderKey, true).apply()
                            }
                        }
                    } else {
                        // The folder request and the Collections query no longer wait for each other
                        if (remembered == null && PerfFeatures.collections) sendCollectionsEarly(libraryDisplayInfo, trace)

                        val item = metadata.await().getOrThrow()
                        if (!sameSession()) return@launchIO
                        val open = planOpen(item, libraryDisplayInfo)

                        _state.update { it.copy(item = DataLoadingState.Success(item)) }
                        if (open.useApprovedOrder) {
                            saveLibraryDisplayInfo(
                                newFilter = libraryDisplayInfo?.filter ?: GetItemsFilter(),
                                newSort = open.sortAndDirection,
                            )
                        }
                        loadResults(true, open.sortAndDirection, recursive, open.filter, useSeriesForPrimary)
                            .join()
                        // The grouped list finds the groups itself; other sorts ask for them
                        if (open.collectionsPage && state.value.items.successValue is ApiRequestPager<*> && sameSession()) {
                            loadCollectionGroups()
                        }
                        if (open.useApprovedOrder && sameSession() && state.value.items is DataLoadingState.Success) {
                            orderPreferences().edit().putBoolean(open.orderKey, true).apply()
                        }
                    }
//                    onResumePage()
                } catch (ex: CancellationException) {
                    throw ex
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
                    // Don't show the deleted collection again from memory or disk
                    savedCollections.invalidateAll()
                    member?.let { user ->
                        itemId.toUUIDOrNull()?.let { folderId ->
                            savedCollectionsStore.delete(user.serverId, user.id, user.rowId, folderId)
                        }
                    }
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
                    val libraryDisplayInfo =
                        LibraryDisplayInfo(
                            userId = user.rowId,
                            itemId = collectionFilter.libraryDisplayInfoIdOverride ?: itemId,
                            sort = newSort.sort,
                            direction = newSort.direction,
                            filter = newFilter,
                            viewOptions = viewOptions,
                        )
                    libraryDisplayInfoCache.saveItemDebounced(libraryDisplayInfo)
                }
            }
        }

        private fun isSlimGrid(viewOptions: ViewOptions = state.value.viewOptions): Boolean =
            viewOptions.type == ViewOptionsType.GRID && !viewOptions.showDetails && !viewOptions.showBackdrop

        override fun saveViewOptions(viewOptions: ViewOptions) {
            val previous = state.value.viewOptions
            displayChanged = true
            position = 0
            _state.update { it.copy(viewOptions = viewOptions) }
            saveLibraryDisplayInfo(viewOptions = viewOptions)
            if (!viewOptions.showBackdrop) {
                viewModelScope.launch(ExceptionHandler() + WholphinDispatchers.IO) {
                    backdropService.clearBackdrop()
                }
            }
            val needsReloadForFields =
                (isSlimGrid(previous) && !isSlimGrid(viewOptions)) || previous.imageType != viewOptions.imageType
            val currentItems = state.value.items.successValue
            if (needsReloadForFields && currentItems != null && currentItems !is ApiRequestPager<*>) {
                loadResults(false, state.value.sortAndDirection, recursive, state.value.filter, useSeriesForPrimary)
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
            emptiedGroup = null
            position = 0
            savedStateHandle.remove<UUID>("collectionId")
            // The grouped list has every collection, so a group is picked from it without a reload. Kid content rules
            // (review round 6): a kid or unknown session fetches fresh through the rules on every group pick
            synchronized(markLock) {
                val kept = if (stillOwner()) collections else null
                if (kept != null) {
                    showCollections(kept) { group }
                    prioritizeMarks(kept.shown(group).take(VIEWPORT_MARKS_BATCH).map { it.id })
                    return
                }
            }
            _state.update { it.copy(collectionGroup = group, items = DataLoadingState.Loading) }
            loadResults(true, state.value.sortAndDirection, recursive, state.value.filter, useSeriesForPrimary)
        }

        override fun prioritizeMarks(ids: List<UUID>) {
            if (ids.isEmpty()) return
            synchronized(marksQueueLock) {
                if (pendingMarkIds.isEmpty()) return
                for (id in ids) {
                    if (id in pendingMarkIds) {
                        prioritizedMarkIds.addLast(id)
                    }
                }
            }
        }

        override fun stampDestination(destination: Destination): Boolean {
            if (!stillOwner() || ceiling != null) return false
            val userId = member?.id ?: return false
            return when (destination) {
                is Destination.MediaItem -> {
                    destination.stampOpening(epoch, userId)
                    true
                }

                is Destination.SeriesOverview -> {
                    destination.stampOpening(epoch, userId)
                    true
                }

                else -> {
                    false
                }
            }
        }

        override fun recordCardWidth(widthPx: Int) {
            savedCollectionsStore.recordCardWidth(widthPx)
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
            viewOptions: ViewOptions = state.value.viewOptions,
        ): GetItemsRequest? {
            val grouped =
                BuildConfig.FLAVOR == "weaselfin" && filter.override == GetItemsFilterOverride.NONE &&
                    request.includeItemTypes == listOf(BaseItemKind.BOX_SET) &&
                    sortAndDirection.sort in listOf(ItemSortBy.SORT_NAME, ItemSortBy.DEFAULT)
            if (!grouped) return null
            val directAdultFolder =
                PerfFeatures.collections && request.recursive == false && request.parentId != null && owner != null && ceiling == null
            val slimGrid = directAdultFolder && isSlimGrid(viewOptions)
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
                // Default poster grids (no details, no backdrop) drop OVERVIEW (~50% smaller JSON).
                fields =
                    when {
                        !PerfFeatures.collections -> {
                            (request.fields.orEmpty() + ItemFields.TAGS + ItemFields.CHILD_COUNT).distinct()
                        }

                        slimGrid && manageMedia -> {
                            slimManageFields
                        }

                        slimGrid -> {
                            slimPosterFields
                        }

                        directAdultFolder && !manageMedia -> {
                            posterFields
                        }

                        else -> {
                            firstCollectionFields
                        }
                    },
                enableImageTypes =
                    if (slimGrid) {
                        // Without a thumb the card shows the backdrop
                        when (viewOptions.imageType) {
                            ViewOptionImageType.THUMB -> listOf(ImageType.THUMB, ImageType.BACKDROP)
                            else -> listOf(viewOptions.imageType.imageType)
                        }
                    } else {
                        request.enableImageTypes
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
            quietRefresh?.cancel()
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
                    val mark = HomeFreshness.mark()
                    val startedAt = System.nanoTime()
                    val request = createGetItemsRequest(sortAndDirection, recursive, filter)
                    val groupedCollections = groupedQuery(request, sortAndDirection, filter)
                    if (groupedCollections != null) {
                        loadCollections(groupedCollections, sortAndDirection, filter)
                        if (verifiedLoad === currentCoroutineContext().job) noteLoaded(mark, startedAt)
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
                        // Cards restored from the last visit are up to 90 s old, so they are checked the next time they show
                        noteLoaded(mark, if (previous != null) startedAt - SKIP_REFRESH_NANOS else startedAt)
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
            onShown: ((CollectionIndex) -> Unit)? = null,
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
            val shown =
                synchronized(markLock) {
                    job.ensureActive()
                    if (displayChanged || !stillOwner() || !listedFolder(read.policy, read.query.parentId) ||
                        state.value.items !is DataLoadingState.Loading ||
                        serverRepository.currentUser != member || serverRepository.currentUserDto?.let {
                            it.id == member?.id && it.policy == read.policy
                        } != true ||
                        revision != HomeFreshness.mark()
                    ) {
                        false
                    } else {
                        showOpening(prefix)
                        PerfTrace.stage("collections_group_shown", trace)
                        true
                    }
                }
            if (!shown) return
            onShown?.invoke(prefix)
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
            onOpeningShown: ((CollectionIndex) -> Unit)? = null,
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
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            openingGroup(read, early?.groupReply, trace, onOpeningShown)
                        }
                    }
                try {
                    whole?.await() ?: GetItemsRequestHandler.execute(api, request).content.items
                } finally {
                    // A late group can never replace the full grid. The scope joins both tasks.
                    preview?.cancel()
                    early?.cancel()
                }
            }

        private fun isAuthOrNotFound(ex: Throwable): Boolean =
            generateSequence(ex) { it.cause }.take(8).any {
                it is InvalidStatusException && (it.status == 401 || it.status == 403 || it.status == 404)
            }

        private fun purgeCurrentFolderCaches() {
            owner?.let { folder ->
                savedCollections.invalidateAll(savedCollections.asMap().keys.filter { it.owner == folder })
                parents.invalidate(folder)
                grids.invalidateAll(grids.asMap().keys.filter { it.owner == folder })
            }
            member?.let { user ->
                savedCollectionsStore.purgeUser(user.serverId, user.id, user.rowId)
            }
        }

        private fun isDefaultCollectionsListing(
            all: GetItemsRequest,
            sortAndDirection: SortAndDirection,
            filter: GetItemsFilter,
        ): Boolean =
            all.recursive == false &&
                all.parentId != null &&
                all.parentId == itemId.toUUIDOrNull() &&
                all.tags.isNullOrEmpty() &&
                sortAndDirection == SortAndDirection.DEFAULT &&
                filter == GetItemsFilter() &&
                state.value.collectionGroup == null

        private fun clearPendingMarkQueue() {
            synchronized(marksQueueLock) {
                pendingMarkIds.clear()
                prioritizedMarkIds.clear()
            }
        }

        private fun nextMarkBatch(maxSize: Int): List<UUID> =
            synchronized(marksQueueLock) {
                if (pendingMarkIds.isEmpty()) return emptyList()
                val batch = ArrayList<UUID>(minOf(maxSize, pendingMarkIds.size))
                while (batch.size < maxSize && prioritizedMarkIds.isNotEmpty()) {
                    val id = prioritizedMarkIds.removeFirst()
                    if (pendingMarkIds.remove(id)) batch.add(id)
                }
                if (batch.size < maxSize) {
                    val it = pendingMarkIds.iterator()
                    while (batch.size < maxSize && it.hasNext()) {
                        batch.add(it.next())
                        it.remove()
                    }
                }
                batch
            }

        /**
         * Every member-scoped collection in the server's sort-name order, group by group.
         *
         * Adults reuse the 30-min SWR memory cache or [SavedCollections] disk/prewarm cache at 0 ms
         * and silently revalidate in the background. Counts and watched/favorite marks start
         * viewport-first (top 28 regular cards split into 2×14 parallel micro-batches), reuse
         * [StreamingServicesCache] for heavy streaming BoxSets (CAN_DELETE-only server lookup when
         * counts are already cached), and drain remaining IDs across 8 concurrent HTTP/2 chunks.
         */
        private suspend fun loadCollections(
            all: GetItemsRequest,
            sortAndDirection: SortAndDirection,
            filter: GetItemsFilter,
            retained: CollectionIndex? = null,
            refreshAtNanos: Long? = null,
        ) {
            // Kid content rules (review round 6): a kid or unknown session never uses the saved list; every open fetches
            // fresh through the rules, and a failed fetch leaves nothing from before on screen
            if (!sameSession()) return
            val trace = PerfTrace.token()
            val now = System.nanoTime()
            val requestJob = currentCoroutineContext()[Job]
            val key = owner?.takeIf { stillOwner() }?.let { GroupKey(it, all, useSeriesForPrimary) }
            var prior: CollectionIndex? = null
            var memoryEntry: CachedCollections? = null
            val initialCached =
                retained ?: synchronized(markLock) {
                    groupKey = key
                    prior = collections
                    openingIndex = null
                    collections = null
                    refreshedIds.clear()
                    memoryEntry = key?.let { savedCollections.getIfPresent(it) }
                    memoryEntry?.index
                }

            var cached = initialCached
            if (cached == null && retained == null && key != null && PerfFeatures.collections &&
                !manageMedia && isDefaultCollectionsListing(all, sortAndDirection, filter)
            ) {
                val user = member
                val folderId = itemId.toUUIDOrNull()
                val policy = serverRepository.currentUserDto?.policy
                if (user != null && folderId != null && policy != null) {
                    val prewarmed =
                        savedCollectionsStore.getMemory(epoch, user, folderId, policy, useSeriesForPrimary)
                    if (prewarmed != null && stillOwner()) {
                        cached = prewarmed.index
                        PerfTrace.stage("collections_memory", trace)
                    } else {
                        val saved =
                            savedCollectionsStore.read(user, folderId, policy, useSeriesForPrimary, trace)
                        if (saved != null && saved.items.isNotEmpty() && stillOwner()) {
                            val diskBuckets = CollectionGroups.buckets(saved.items, PerfFeatures.collections)
                            val diskIndex = CollectionIndex.build(diskBuckets, useSeriesForPrimary, null)
                            savedCollectionsStore.putMemory(
                                epoch = epoch,
                                user = user,
                                folderId = folderId,
                                policy = policy,
                                useSeriesForPrimary = useSeriesForPrimary,
                                index = diskIndex,
                                fromDisk = true,
                                savedAtMillis = saved.savedAt,
                            )
                            cached = diskIndex
                            PerfTrace.stage("collections_disk", trace)
                        }
                    }
                }
            }

            // Status only (marks and title counts) for cards the fresh reply lists, never a card from before
            val known = if (PerfFeatures.collections) cached ?: prior else cached
            _state.update { it.copy(sortAndDirection = sortAndDirection, filter = filter) }

            val entry = memoryEntry
            if (cached != null) {
                if (retained == null && entry != null) {
                    val ageNanos = now - entry.fetchedAtNanos
                    val isFreshMemory = ageNanos in 0 until FRESH_MEMORY_NANOS && entry.freshnessMark == HomeFreshness.mark()
                    PerfTrace.stage("collections_memory", trace)
                    if (!isFreshMemory) PerfTrace.stage("collections_swr_memory", trace)
                    showCollections(cached)
                    if (isFreshMemory && entry.statusComplete && ageNanos in 0 until SKIP_REFRESH_NANOS) {
                        synchronized(markLock) {
                            if (sameSession()) {
                                verifiedLoad = requestJob
                                validUntil = minOf(validUntil, entry.fetchedAtNanos + FRESH_MEMORY_NANOS)
                            }
                        }
                        return
                    }
                } else if (retained == null) {
                    // Prewarmed or disk snapshot: publish immediately (0 ms spinner!) and run silent SWR refresh.
                    showCollections(cached)
                }
            } else {
                PerfTrace.stage("collections_cold", trace)
                _state.update { it.copy(items = DataLoadingState.Loading, openingGroup = false, backgroundLoading = LoadingState.Loading) }
            }

            val deferredDeleteHint = PerfFeatures.collections && ItemFields.CAN_DELETE !in all.fields.orEmpty()
            val statusFieldsHint =
                when {
                    deferredDeleteHint -> listOf(ItemFields.CHILD_COUNT, ItemFields.CAN_DELETE)
                    PerfFeatures.collections -> listOf(ItemFields.CHILD_COUNT)
                    else -> null
                }
            val prefetchedStatus = ConcurrentHashMap<UUID, BaseItemDto>()
            val prefetchedQueried = ConcurrentHashMap.newKeySet<UUID>()
            val speculativeStartedIds = ConcurrentHashMap.newKeySet<UUID>()
            val speculativeFailure = AtomicReference<Throwable?>(null)
            val viewportMarksRecorded = AtomicBoolean(false)
            var speculativeViewportJob: Job? = null
            var speculativeRemainingJob: Job? = null

            try {
                val firstRequest = all.copy(enableUserData = false)
                val folderServer = serverRepository.currentServer?.let { it.id to it.version }
                val userId = member?.id

                val finalIndex: CollectionIndex? =
                    coroutineScope {
                        fun startViewportMarks(cards: List<BaseItem>) {
                            if (speculativeViewportJob != null || !PerfFeatures.collections || !stillOwner() || userId == null) return
                            val topIds =
                                cards
                                    .asSequence()
                                    .filterNot { StreamingCollections.isStreamingCollection(it.data) }
                                    .take(VIEWPORT_MARKS_BATCH)
                                    .map { it.id }
                                    .toList()
                            if (topIds.isEmpty()) return
                            speculativeStartedIds.addAll(topIds)
                            val microBatches = topIds.chunked(VIEWPORT_MICRO_BATCH)
                            speculativeViewportJob =
                                launch(WholphinDispatchers.IO) {
                                    val allSucceeded = AtomicBoolean(true)
                                    coroutineScope {
                                        for (batchIds in microBatches) {
                                            launch(WholphinDispatchers.IO) {
                                                try {
                                                    val items =
                                                        GetItemsRequestHandler
                                                            .execute(
                                                                api,
                                                                GetItemsRequest(
                                                                    userId = userId,
                                                                    ids = batchIds,
                                                                    fields = statusFieldsHint,
                                                                    enableImages = false,
                                                                    enableImageTypes = null,
                                                                    enableUserData = true,
                                                                    enableTotalRecordCount = false,
                                                                ),
                                                            ).content.items
                                                    currentCoroutineContext().ensureActive()
                                                    if (!sameSession()) {
                                                        allSucceeded.set(false)
                                                        return@launch
                                                    }
                                                    prefetchedQueried.addAll(batchIds)
                                                    for (dto in items) prefetchedStatus[dto.id] = dto
                                                    applySpeculativeStatus(items, key)
                                                } catch (ex: CancellationException) {
                                                    throw ex
                                                } catch (ex: Exception) {
                                                    allSucceeded.set(false)
                                                    if (isAuthOrNotFound(ex) || ex.isStaleSession()) {
                                                        speculativeFailure.compareAndSet(null, ex)
                                                    } else {
                                                        Timber.d(ex, "Speculative viewport marks skipped")
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    if (allSucceeded.get() && sameSession() && topIds.size >= VIEWPORT_MARKS_BATCH &&
                                        viewportMarksRecorded.compareAndSet(false, true)
                                    ) {
                                        PerfTrace.stage("collections_viewport_marks_ready", trace)
                                    }
                                }
                        }

                        // On SWR / disk hit with a full catalog, fire top-28 viewport marks AND remaining regular
                        // chunks at t=0 in parallel with the 693-item listing so all marks finish ~600-800 ms sooner.
                        if (cached != null && PerfFeatures.collections && stillOwner() &&
                            (
                                cached.cards.size > VIEWPORT_MARKS_BATCH ||
                                    cached.cards.any { StreamingCollections.isStreamingCollection(it.data) }
                            )
                        ) {
                            startViewportMarks(cached.cards)
                            if (userId != null) {
                                val cachedRemainingIds =
                                    cached.cards
                                        .asSequence()
                                        .filterNot { StreamingCollections.isStreamingCollection(it.data) }
                                        .drop(VIEWPORT_MARKS_BATCH)
                                        .map { it.id }
                                        .filterNot { it in speculativeStartedIds }
                                        .toList()
                                if (cachedRemainingIds.isNotEmpty()) {
                                    speculativeStartedIds.addAll(cachedRemainingIds)
                                    val specSem = Semaphore(MARKS_CONCURRENCY)
                                    speculativeRemainingJob =
                                        launch(WholphinDispatchers.IO) {
                                            coroutineScope {
                                                for (chunkIds in cachedRemainingIds.chunked(MARKS_CHUNK_SIZE)) {
                                                    launch(WholphinDispatchers.IO) {
                                                        try {
                                                            val items =
                                                                specSem.withPermit {
                                                                    GetItemsRequestHandler
                                                                        .execute(
                                                                            api,
                                                                            GetItemsRequest(
                                                                                userId = userId,
                                                                                ids = chunkIds,
                                                                                fields = statusFieldsHint,
                                                                                enableImages = false,
                                                                                enableImageTypes = null,
                                                                                enableUserData = true,
                                                                                enableTotalRecordCount = false,
                                                                            ),
                                                                        ).content.items
                                                                }
                                                            currentCoroutineContext().ensureActive()
                                                            if (!sameSession()) return@launch
                                                            prefetchedQueried.addAll(chunkIds)
                                                            for (dto in items) prefetchedStatus[dto.id] = dto
                                                            applySpeculativeStatus(items, key)
                                                        } catch (ex: CancellationException) {
                                                            throw ex
                                                        } catch (ex: Exception) {
                                                            if (isAuthOrNotFound(ex) || ex.isStaleSession()) {
                                                                speculativeFailure.compareAndSet(null, ex)
                                                            } else {
                                                                Timber.d(ex, "Speculative remaining marks chunk skipped")
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                }
                            }
                        }

                        val received =
                            firstCards(
                                request = firstRequest,
                                sort = sortAndDirection,
                                filter = filter,
                                offerGroup = key != null && known == null,
                                trace = trace,
                                onOpeningShown = { prefix ->
                                    if (prefix.cards.size >= MIN_EARLY_VIEWPORT_MARKS) {
                                        startViewportMarks(prefix.cards)
                                    }
                                },
                            )

                        speculativeFailure.get()?.let { throw it }
                        currentCoroutineContext().ensureActive()
                        if (!sameSession()) {
                            speculativeViewportJob?.cancel()
                            speculativeRemainingJob?.cancel()
                            return@coroutineScope null
                        }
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
                        if (!sameSession()) {
                            speculativeViewportJob?.cancel()
                            speculativeRemainingJob?.cancel()
                            return@coroutineScope null
                        }
                        PerfTrace.stage("collections_query_ready", trace)
                        val buckets = CollectionGroups.buckets(fresh, PerfFeatures.collections)
                        val preview = synchronized(markLock) { openingIndex }
                        PerfTrace.stage("collections_grouped", trace)
                        val deferredDelete = PerfFeatures.collections && ItemFields.CAN_DELETE !in listing.fields.orEmpty()
                        val baseKnown = preview ?: synchronized(markLock) { collections } ?: known
                        var first = CollectionIndex.build(buckets, useSeriesForPrimary, baseKnown, deferredDelete)
                        if (prefetchedStatus.isNotEmpty()) {
                            val preMarks = prefetchedStatus.mapValues { it.value.userData }
                            val preCounts = prefetchedStatus.mapNotNull { (id, dto) -> dto.childCount?.let { id to it } }.toMap()
                            first = first.withStatus(preMarks, preCounts, deletable = null)
                        }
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
                        val fetchedNanos = refreshAtNanos ?: System.nanoTime()
                        val publishedInitial: CollectionIndex? =
                            synchronized(markLock) {
                                requestJob?.ensureActive()
                                if (!sameSession()) {
                                    null
                                } else {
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
                                    if (key != null && stillOwner()) {
                                        savedCollections.put(
                                            key,
                                            CachedCollections(
                                                index = initial,
                                                fetchedAtNanos = fetchedNanos,
                                                freshnessMark = revision,
                                                statusComplete = fresh.isEmpty(),
                                            ),
                                        )
                                    }
                                    // Back may now hide this page without cancelling the pending marks and counts.
                                    verifiedLoad = requestJob
                                    if (refreshAtNanos != null) validUntil = maxOf(validUntil, refreshAtNanos + FRESH_MEMORY_NANOS)
                                    if (initial !== cached) showCollections(initial)
                                    initial
                                }
                            }
                        if (publishedInitial == null || fresh.isEmpty() || !sameSession()) {
                            speculativeViewportJob?.cancel()
                            speculativeRemainingJob?.cancel()
                            return@coroutineScope null
                        }

                        // Keep shared memory warm with the fresh listing before background marks finish.
                        updateSharedMemory(publishedInitial, fromDisk = false)

                        PerfTrace.stage("collections_marks_start", trace)
                        val statusFields =
                            when {
                                deferredDelete -> listOf(ItemFields.CHILD_COUNT, ItemFields.CAN_DELETE)
                                PerfFeatures.collections -> listOf(ItemFields.CHILD_COUNT)
                                else -> null
                            }
                        val useChunkedMarks =
                            PerfFeatures.collections &&
                                stillOwner() &&
                                userId != null &&
                                (
                                    publishedInitial.cards.size > VIEWPORT_MARKS_BATCH ||
                                        publishedInitial.cards.any { StreamingCollections.isStreamingCollection(it.data) }
                                )

                        if (useChunkedMarks) {
                            loadChunkedCollectionStatus(
                                userId = userId!!,
                                first = first,
                                fresh = fresh,
                                statusFields = statusFields,
                                deferredDelete = deferredDelete,
                                speculativeViewportJob = speculativeViewportJob,
                                speculativeRemainingJob = speculativeRemainingJob,
                                speculativeStartedIds = speculativeStartedIds,
                                speculativeFailure = speculativeFailure,
                                viewportMarksRecorded = viewportMarksRecorded,
                                prefetchedStatus = prefetchedStatus,
                                prefetchedQueried = prefetchedQueried,
                                key = key,
                                requestJob = requestJob,
                                fetchedNanos = fetchedNanos,
                                refreshAtNanos = refreshAtNanos,
                                trace = trace,
                            )
                        } else {
                            speculativeViewportJob?.cancel()
                            speculativeRemainingJob?.cancel()
                            loadSingleCollectionStatus(
                                listing = listing,
                                buckets = buckets,
                                first = first,
                                fresh = fresh,
                                statusFields = statusFields,
                                deferredDelete = deferredDelete,
                                key = key,
                                requestJob = requestJob,
                                fetchedNanos = fetchedNanos,
                                refreshAtNanos = refreshAtNanos,
                                trace = trace,
                            )
                        }
                    }
                if (finalIndex != null && sameSession()) {
                    persistCollectionsSnapshot(finalIndex)
                    loadStreamingMarks(finalIndex, key)
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                currentCoroutineContext().ensureActive()
                val listed =
                    synchronized(markLock) {
                        (verifiedLoad === requestJob).also {
                            verifiedLoad = null
                            openingIndex = null
                        }
                    }
                Timber.e(ex, "Exception while loading collections")
                val denied = isAuthOrNotFound(ex)
                if (denied || ex.isStaleSession()) {
                    purgeCurrentFolderCaches()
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
                } else if (retained == null && !listed) {
                    // The saved cards stay, but they may be old
                    showToast(context, context.getString(R.string.pinned_server_error))
                }
            } finally {
                clearPendingMarkQueue()
                if (!sameSession()) discardOpening()
            }
        }

        /**
         * The streaming services' favourite and watched marks, last and a few at a time: to answer, the server counts
         * the unwatched titles of each service, so nothing else on the page waits for them.
         */
        private suspend fun loadStreamingMarks(
            index: CollectionIndex,
            key: GroupKey?,
        ) {
            if (!PerfFeatures.collections || !stillOwner()) return
            val userId = member?.id ?: return
            val before = collections
            val streamingIds = index.cards.filter { StreamingCollections.isStreamingCollection(it.data) }.map { it.id }
            for (ids in streamingIds.chunked(STREAMING_MARKS_CHUNK)) {
                val items =
                    try {
                        GetItemsRequestHandler
                            .execute(
                                api,
                                GetItemsRequest(
                                    userId = userId,
                                    ids = ids,
                                    fields = null,
                                    enableImages = false,
                                    enableImageTypes = null,
                                    enableUserData = true,
                                    enableTotalRecordCount = false,
                                ),
                            ).content.items
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        if (isAuthOrNotFound(ex) || ex.isStaleSession()) throw ex
                        Timber.w(ex, "Couldn't load the streaming services' marks")
                        return
                    }
                currentCoroutineContext().ensureActive()
                if (!sameSession()) return
                applySpeculativeStatus(items, key)
            }
            collections?.takeIf { it !== before }?.let { persistCollectionsSnapshot(it) }
        }

        private fun applySpeculativeStatus(
            items: List<BaseItemDto>,
            key: GroupKey?,
        ) {
            if (items.isEmpty()) return
            val userData = items.associate { it.id to it.userData }
            val counts = items.mapNotNull { dto -> dto.childCount?.let { dto.id to it } }.toMap()
            synchronized(markLock) {
                if (!sameSession()) return
                val marks = if (refreshedIds.isEmpty()) userData else userData - refreshedIds
                val opening = openingIndex
                if (opening != null) {
                    val updated = opening.withStatus(marks, counts, deletable = null)
                    if (updated !== opening) showOpening(updated)
                    return
                }
                val current = collections ?: return
                val updated = current.withStatus(marks, counts, deletable = null)
                if (updated !== current) {
                    if (key != null && stillOwner()) {
                        val existing = savedCollections.getIfPresent(key)
                        savedCollections.put(
                            key,
                            CachedCollections(
                                index = updated,
                                fetchedAtNanos = existing?.fetchedAtNanos ?: System.nanoTime(),
                                freshnessMark = existing?.freshnessMark ?: revision,
                                statusComplete = existing?.statusComplete ?: false,
                            ),
                        )
                    }
                    showCollections(updated)
                }
            }
        }

        private suspend fun loadSingleCollectionStatus(
            listing: GetItemsRequest,
            buckets: Map<String?, List<BaseItemDto>>,
            first: CollectionIndex,
            fresh: List<BaseItemDto>,
            statusFields: List<ItemFields>?,
            deferredDelete: Boolean,
            key: GroupKey?,
            requestJob: Job?,
            fetchedNanos: Long,
            refreshAtNanos: Long?,
            trace: Long?,
        ): CollectionIndex? {
            // Settings may open over this page. If Delete was hidden on entry, collect its
            // server permission with the counts so enabling it later still uses a server verdict.
            val status =
                GetItemsRequestHandler
                    .execute(
                        api,
                        listing.copy(
                            fields = statusFields,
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
            return synchronized(markLock) {
                requestJob?.ensureActive()
                val current = collections ?: return null
                if (!sameSession() || !current.sameQuery(first)) return null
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
                if (sameSession()) {
                    if (key != null && stillOwner()) {
                        savedCollections.put(
                            key,
                            CachedCollections(
                                index = last,
                                fetchedAtNanos = fetchedNanos,
                                freshnessMark = revision,
                                statusComplete = true,
                            ),
                        )
                    }
                    if (refreshAtNanos != null) validUntil = maxOf(validUntil, refreshAtNanos + FRESH_MEMORY_NANOS)
                    if (last !== current) showCollections(last)
                }
                last
            }
        }

        /**
         * Fast adult status pass (all stages run in parallel with no serial viewport barrier):
         * 1. Priority viewport micro-batches (top 28 regular collections split into 2×14 parallel
         *    requests, if not already prefetched at t=0);
         * 2. Streaming services counts reused directly from [StreamingServicesCache] (no slow server
         *    UserData): IDs missing counts use `statusFields` with `enableUserData = false`, while
         *    IDs that already have cached counts only fetch `ItemFields.CAN_DELETE` (omitting slow
         *    `ItemFields.CHILD_COUNT`) when [deferredDelete] is true;
         * 3. Parallel HTTP/2 chunking ([MARKS_CONCURRENCY] = 8, [MARKS_CHUNK_SIZE] = 32) with dynamic
         *    [prioritizeMarks] support when the user picks a group chip or scrolls.
         */
        private suspend fun loadChunkedCollectionStatus(
            userId: UUID,
            first: CollectionIndex,
            fresh: List<BaseItemDto>,
            statusFields: List<ItemFields>?,
            deferredDelete: Boolean,
            speculativeViewportJob: Job?,
            speculativeRemainingJob: Job?,
            speculativeStartedIds: MutableSet<UUID>,
            speculativeFailure: AtomicReference<Throwable?>,
            viewportMarksRecorded: AtomicBoolean,
            prefetchedStatus: ConcurrentHashMap<UUID, BaseItemDto>,
            prefetchedQueried: MutableSet<UUID>,
            key: GroupKey?,
            requestJob: Job?,
            fetchedNanos: Long,
            refreshAtNanos: Long?,
            trace: Long?,
        ): CollectionIndex? {
            val (streamingCards, regularCards) =
                first.cards.partition { StreamingCollections.isStreamingCollection(it.data) }
            val returnedIds = ConcurrentHashMap.newKeySet<UUID>()
            val queriedIds = ConcurrentHashMap.newKeySet<UUID>()
            val allDeletable = ConcurrentHashMap.newKeySet<UUID>()

            fun applyProgressiveBatch(
                items: List<BaseItemDto>,
                includeUserData: Boolean,
            ) {
                if (items.isEmpty()) return
                val userData = if (includeUserData) items.associate { it.id to it.userData } else emptyMap()
                val counts = items.mapNotNull { dto -> dto.childCount?.let { dto.id to it } }.toMap()
                if (deferredDelete) {
                    for (dto in items) {
                        if (dto.type == BaseItemKind.BOX_SET && dto.canDelete == true) allDeletable.add(dto.id)
                    }
                }
                if (userData.isEmpty() && counts.isEmpty()) return
                synchronized(markLock) {
                    requestJob?.ensureActive()
                    val current = collections ?: return
                    if (!sameSession() || !current.sameQuery(first)) return
                    val marks = if (refreshedIds.isEmpty()) userData else userData - refreshedIds
                    val next = current.withStatus(marks, counts, deletable = null)
                    if (next !== current && sameSession()) {
                        if (key != null && stillOwner()) {
                            savedCollections.put(
                                key,
                                CachedCollections(
                                    index = next,
                                    fetchedAtNanos = fetchedNanos,
                                    freshnessMark = revision,
                                    statusComplete = false,
                                ),
                            )
                        }
                        showCollections(next)
                    }
                }
            }

            // Top 28 regular collections not already started at t=0 / firstGroup.
            val viewportMissing =
                regularCards
                    .take(VIEWPORT_MARKS_BATCH)
                    .map { it.id }
                    .filterNot { it in speculativeStartedIds || it in prefetchedQueried }

            // Queue remaining regular collection IDs in top-down display order.
            val remainingRegularIds =
                regularCards
                    .drop(VIEWPORT_MARKS_BATCH)
                    .map { it.id }
                    .filterNot { it in speculativeStartedIds || it in prefetchedQueried }
            synchronized(marksQueueLock) {
                pendingMarkIds.clear()
                prioritizedMarkIds.clear()
                pendingMarkIds.addAll(remainingRegularIds)
            }

            // If user already picked a non-ALL group while loading, prioritize its top cards immediately.
            state.value.collectionGroup?.let { activeGroup ->
                prioritizeMarks(first.shown(activeGroup).take(VIEWPORT_MARKS_BATCH).map { it.id })
            }

            val semaphore = Semaphore(MARKS_CONCURRENCY)
            coroutineScope {
                // Launch viewport micro-batches (2×14) and join any t=0 speculative batch IN PARALLEL
                // with regular workers and streaming BoxSets (no serial barrier before workers start).
                if (viewportMissing.isNotEmpty() || speculativeViewportJob != null) {
                    launch(WholphinDispatchers.IO) {
                        coroutineScope {
                            if (speculativeViewportJob != null) {
                                launch(WholphinDispatchers.IO) {
                                    speculativeViewportJob.join()
                                    speculativeFailure.get()?.let { throw it }
                                }
                            }
                            for (batchIds in viewportMissing.chunked(VIEWPORT_MICRO_BATCH)) {
                                launch(WholphinDispatchers.IO) {
                                    val viewportItems =
                                        GetItemsRequestHandler
                                            .execute(
                                                api,
                                                GetItemsRequest(
                                                    userId = userId,
                                                    ids = batchIds,
                                                    fields = statusFields,
                                                    enableImages = false,
                                                    enableImageTypes = null,
                                                    enableUserData = true,
                                                    enableTotalRecordCount = false,
                                                ),
                                            ).content.items
                                    currentCoroutineContext().ensureActive()
                                    if (!sameSession()) return@launch
                                    queriedIds.addAll(batchIds)
                                    for (dto in viewportItems) returnedIds.add(dto.id)
                                    applyProgressiveBatch(viewportItems, includeUserData = true)
                                }
                            }
                        }
                        if (sameSession() && speculativeStartedIds.all { it in prefetchedQueried } &&
                            viewportMarksRecorded.compareAndSet(false, true)
                        ) {
                            PerfTrace.stage("collections_viewport_marks_ready", trace)
                        }
                    }
                }

                if (speculativeRemainingJob != null) {
                    launch(WholphinDispatchers.IO) {
                        speculativeRemainingJob.join()
                        speculativeFailure.get()?.let { throw it }
                    }
                }

                // Parallel HTTP/2 workers for regular collections.
                val workerCount =
                    if (remainingRegularIds.isEmpty()) {
                        0
                    } else {
                        minOf(MARKS_CONCURRENCY, (remainingRegularIds.size + MARKS_CHUNK_SIZE - 1) / MARKS_CHUNK_SIZE)
                    }
                repeat(workerCount) {
                    launch(WholphinDispatchers.IO) {
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            if (!sameSession()) break
                            val batchIds = nextMarkBatch(MARKS_CHUNK_SIZE)
                            if (batchIds.isEmpty()) break
                            val batchItems =
                                semaphore.withPermit {
                                    GetItemsRequestHandler
                                        .execute(
                                            api,
                                            GetItemsRequest(
                                                userId = userId,
                                                ids = batchIds,
                                                fields = statusFields,
                                                enableImages = false,
                                                enableImageTypes = null,
                                                enableUserData = true,
                                                enableTotalRecordCount = false,
                                            ),
                                        ).content.items
                                }
                            currentCoroutineContext().ensureActive()
                            if (!sameSession()) break
                            queriedIds.addAll(batchIds)
                            for (dto in batchItems) returnedIds.add(dto.id)
                            applyProgressiveBatch(batchItems, includeUserData = true)
                        }
                    }
                }

                // Heavy streaming BoxSets: reuse StreamingServicesCache first, then split fallback cleanly:
                // 1) IDs missing cached childCount -> statusFields (CHILD_COUNT + optional CAN_DELETE), enableUserData=false;
                // 2) IDs with cached childCount needing CAN_DELETE -> CAN_DELETE ONLY (no slow CHILD_COUNT!), enableUserData=false.
                if (streamingCards.isNotEmpty()) {
                    launch(WholphinDispatchers.IO) {
                        val streamingIds = streamingCards.map { it.id }.toSet()
                        val cachedServices =
                            runCatching { streamingServicesCache.get(api, userId, namesOnly = true) }
                                .onFailure { ex ->
                                    if (ex is CancellationException) throw ex
                                    if (isAuthOrNotFound(ex) || ex.isStaleSession()) throw ex
                                }.getOrDefault(emptyList())
                        currentCoroutineContext().ensureActive()
                        if (!sameSession()) return@launch
                        val matchedFromCache = cachedServices.filter { it.id in streamingIds }
                        if (matchedFromCache.isNotEmpty()) {
                            applyProgressiveBatch(matchedFromCache, includeUserData = false)
                        }
                        val cachedIdsWithCount =
                            matchedFromCache
                                .mapNotNull { dto -> dto.id.takeIf { dto.childCount != null } }
                                .toSet()
                        val missingCountIds = streamingCards.map { it.id }.filterNot { it in cachedIdsWithCount }
                        val deleteOnlyIds =
                            if (deferredDelete) {
                                streamingCards.map { it.id }.filter { it in cachedIdsWithCount }
                            } else {
                                emptyList()
                            }
                        coroutineScope {
                            if (missingCountIds.isNotEmpty()) {
                                for (chunkIds in missingCountIds.chunked(6)) {
                                    launch(WholphinDispatchers.IO) {
                                        val missingItems =
                                            GetItemsRequestHandler
                                                .execute(
                                                    api,
                                                    GetItemsRequest(
                                                        userId = userId,
                                                        ids = chunkIds,
                                                        fields = statusFields,
                                                        enableImages = false,
                                                        enableImageTypes = null,
                                                        enableUserData = false,
                                                        enableTotalRecordCount = false,
                                                    ),
                                                ).content.items
                                        currentCoroutineContext().ensureActive()
                                        if (!sameSession()) return@launch
                                        queriedIds.addAll(chunkIds)
                                        for (dto in missingItems) returnedIds.add(dto.id)
                                        applyProgressiveBatch(missingItems, includeUserData = false)
                                    }
                                }
                            }
                            if (deleteOnlyIds.isNotEmpty()) {
                                launch(WholphinDispatchers.IO) {
                                    val deleteItems =
                                        GetItemsRequestHandler
                                            .execute(
                                                api,
                                                GetItemsRequest(
                                                    userId = userId,
                                                    ids = deleteOnlyIds,
                                                    fields = listOf(ItemFields.CAN_DELETE),
                                                    enableImages = false,
                                                    enableImageTypes = null,
                                                    enableUserData = false,
                                                    enableTotalRecordCount = false,
                                                ),
                                            ).content.items
                                    currentCoroutineContext().ensureActive()
                                    if (!sameSession()) return@launch
                                    queriedIds.addAll(deleteOnlyIds)
                                    for (dto in deleteItems) returnedIds.add(dto.id)
                                    applyProgressiveBatch(deleteItems, includeUserData = false)
                                }
                            }
                        }
                    }
                }
            }

            // Reconcile the completed speculative viewport batch (including fail-closed auth errors or transient retries).
            speculativeFailure.get()?.let { throw it }
            queriedIds.addAll(prefetchedQueried)
            if (prefetchedStatus.isNotEmpty()) {
                val prefetchedList = prefetchedStatus.values.toList()
                for (dto in prefetchedList) {
                    returnedIds.add(dto.id)
                }
                applyProgressiveBatch(prefetchedList, includeUserData = true)
            }
            val speculativeMissed =
                regularCards
                    .map { it.id }
                    .filter { it in speculativeStartedIds && it !in prefetchedQueried }
            if (speculativeMissed.isNotEmpty() && sameSession()) {
                coroutineScope {
                    for (retryChunk in speculativeMissed.chunked(MARKS_CHUNK_SIZE)) {
                        launch(WholphinDispatchers.IO) {
                            val retryItems =
                                GetItemsRequestHandler
                                    .execute(
                                        api,
                                        GetItemsRequest(
                                            userId = userId,
                                            ids = retryChunk,
                                            fields = statusFields,
                                            enableImages = false,
                                            enableImageTypes = null,
                                            enableUserData = true,
                                            enableTotalRecordCount = false,
                                        ),
                                    ).content.items
                            currentCoroutineContext().ensureActive()
                            if (!sameSession()) return@launch
                            queriedIds.addAll(retryChunk)
                            for (dto in retryItems) returnedIds.add(dto.id)
                            applyProgressiveBatch(retryItems, includeUserData = true)
                        }
                    }
                }
                if (!sameSession()) return null
                if (viewportMarksRecorded.compareAndSet(false, true)) {
                    PerfTrace.stage("collections_viewport_marks_ready", trace)
                }
            }

            currentCoroutineContext().ensureActive()
            PerfTrace.stage("collections_marks_ready", trace)
            val missingIds = queriedIds - returnedIds
            val finalDeletable = if (deferredDelete) allDeletable.toSet() else null
            return synchronized(markLock) {
                requestJob?.ensureActive()
                val current = collections ?: return null
                if (!sameSession() || !current.sameQuery(first)) return null
                val last =
                    when {
                        missingIds.isNotEmpty() && current.cards.any { it.id in missingIds } -> {
                            val remaining = fresh.filterNot { it.id in missingIds }
                            val grouped = CollectionGroups.buckets(remaining, PerfFeatures.collections)
                            CollectionIndex.build(grouped, useSeriesForPrimary, current, deferredDelete).let { rebuilt ->
                                if (finalDeletable != null) {
                                    rebuilt.withStatus(emptyMap(), emptyMap(), finalDeletable)
                                } else {
                                    rebuilt
                                }
                            }
                        }

                        finalDeletable != null -> {
                            current.withStatus(emptyMap(), emptyMap(), finalDeletable)
                        }

                        else -> {
                            current
                        }
                    }
                requestJob?.ensureActive()
                if (sameSession()) {
                    if (key != null && stillOwner()) {
                        savedCollections.put(
                            key,
                            CachedCollections(
                                index = last,
                                fetchedAtNanos = fetchedNanos,
                                freshnessMark = revision,
                                statusComplete = true,
                            ),
                        )
                    }
                    if (refreshAtNanos != null) validUntil = maxOf(validUntil, refreshAtNanos + FRESH_MEMORY_NANOS)
                    if (last !== current) showCollections(last)
                }
                last
            }
        }

        private suspend fun updateSharedMemory(
            index: CollectionIndex,
            fromDisk: Boolean,
        ) {
            if (!PerfFeatures.collections || !stillOwner() || ceiling != null || manageMedia || displayChanged) return
            val page = state.value
            if (page.collectionGroup != null || page.filter != GetItemsFilter() || page.sortAndDirection != SortAndDirection.DEFAULT) return
            val user = member ?: return
            val folderId = itemId.toUUIDOrNull() ?: return
            val policy = serverRepository.currentUserDto?.policy ?: return
            savedCollectionsStore.putMemory(epoch, user, folderId, policy, useSeriesForPrimary, index, fromDisk)
        }

        private suspend fun persistCollectionsSnapshot(index: CollectionIndex) {
            if (!PerfFeatures.collections || !stillOwner() || ceiling != null || manageMedia || displayChanged || index.cards.isEmpty()) {
                return
            }
            val page = state.value
            if (page.item.successValue
                    ?.data
                    ?.collectionType != CollectionType.BOXSETS
            ) {
                return
            }
            if (page.collectionGroup != null || page.filter != GetItemsFilter() || page.sortAndDirection != SortAndDirection.DEFAULT) return
            val user = member ?: return
            val folderId = itemId.toUUIDOrNull() ?: return
            val policy = serverRepository.currentUserDto?.policy ?: return
            savedCollectionsStore.putMemory(epoch, user, folderId, policy, useSeriesForPrimary, index, fromDisk = false)
            savedCollectionsStore.write(
                user = user,
                folderId = folderId,
                policy = policy,
                index = index,
                useSeriesForPrimary = useSeriesForPrimary,
            ) {
                sameSession() &&
                    stillOwner() &&
                    serverRepository.currentUser == user &&
                    serverRepository.currentUserDto?.let { it.id == user.id && it.policy == policy } == true
            }
        }

        private fun showCollections(
            all: CollectionIndex,
            selection: (CollectionFolderState) -> String? = { it.collectionGroup ?: emptiedGroup },
        ) {
            if (!sameSession()) return
            openingIndex = null
            collections = all
            var emptied: String? = null
            _state.update {
                val picked = selection(it)
                val group = picked?.takeIf { group -> group in all.titles }
                emptied = picked.takeIf { _ -> group == null && it.filter != GetItemsFilter() }
                it.copy(
                    items = DataLoadingState.Success(all.shown(group)),
                    openingGroup = false,
                    backgroundLoading = LoadingState.Success,
                    collectionGroups = all.titles,
                    collectionGroup = group,
                )
            }
            emptiedGroup = emptied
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
                val changed =
                    synchronized(markLock) {
                        if (!sameSession()) return
                        val old = collections ?: openingIndex ?: return
                        if (updated.userData == null || old.cards.none { it.id == itemId }) return
                        refreshedIds += itemId
                        val next = old.withMarks(mapOf(itemId to updated.userData))
                        if (next !== old && old === openingIndex) {
                            showOpening(next)
                            null
                        } else if (next !== old) {
                            if (stillOwner()) {
                                groupKey?.let { key ->
                                    val existing = savedCollections.getIfPresent(key)
                                    savedCollections.put(
                                        key,
                                        CachedCollections(
                                            index = next,
                                            fetchedAtNanos = existing?.fetchedAtNanos ?: System.nanoTime(),
                                            freshnessMark = existing?.freshnessMark ?: revision,
                                            statusComplete = existing?.statusComplete ?: false,
                                        ),
                                    )
                                }
                            }
                            showCollections(next)
                            next
                        } else {
                            null
                        }
                    }
                if (changed != null) updateSharedMemory(changed, fromDisk = false)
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
                    val collectionType =
                        state.value.item.successValue
                            ?.data
                            ?.collectionType
                    val libraryTab = collectionType == CollectionType.MOVIES || collectionType == CollectionType.TVSHOWS
                    val pageSize = if (libraryTab) LIBRARY_TAB_PAGE_SIZE else DEFAULT_PAGE_SIZE
                    val newPager =
                        ApiRequestPager(
                            api,
                            request,
                            GetItemsRequestHandler,
                            viewModelScope,
                            pageSize = pageSize,
                            cacheSize = if (libraryTab) LIBRARY_TAB_CACHED_PAGES else 8L,
                            useSeriesForPrimary = useSeriesForPrimary,
                            readAheadPages = if (libraryTab) LIBRARY_TAB_READ_AHEAD else 0,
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
            val collectionType = item?.data?.collectionType
            val isLibraryTab = collectionType == CollectionType.MOVIES || collectionType == CollectionType.TVSHOWS
            val includeItemTypes =
                collectionType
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
                        imageTypeLimit = if (isLibraryTab) 1 else null,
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
                                    if (collectionType == CollectionType.MOVIES) {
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
                                    if (collectionType == CollectionType.MOVIES) {
                                        add(SortOrder.ASCENDING)
                                    }
                                }
                            },
                        // Collections show their title count on the card
                        fields =
                            if (collectionType == CollectionType.BOXSETS) {
                                SlimItemFields + ItemFields.CHILD_COUNT
                            } else {
                                SlimItemFields
                            },
                    ),
                    // An unset UI type filter must not erase BOX_SET from the library query:
                    // ordering selection below relies on the effective query, not just the page title.
                    overwriteIncludeTypes =
                        BuildConfig.FLAVOR != "weaselfin" ||
                            collectionType != CollectionType.BOXSETS || filter.includeItemTypes != null,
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
            stampDestination(destination)
            release()
            navigationManager.navigateTo(destination)
        }

        fun release() {
            themeSongPlayer.stop(owner = this)
        }

        fun onResumePage() {
            viewModelScope.launchIO {
                state.value.item.successValue?.let {
                    Timber.v("onResumePage: %s", state.value.items::class)
                    if (it.type == BaseItemKind.BOX_SET && state.value.items !is DataLoadingState.Error) {
                        themeSongPlayer.playThemeFor(it.id, owner = this@CollectionFolderViewModel)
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

    /** Prioritize background status/marks fetching for [ids] (e.g. visible viewport on scroll/group pick). */
    fun prioritizeMarks(ids: List<UUID>) {}

    /** Stamp [destination] with the live adult session epoch and userId, returning true when stamped. */
    fun stampDestination(destination: Destination): Boolean = false

    /** Record the measured card width so poster preloads match Coil's memory cache key. */
    fun recordCardWidth(widthPx: Int) {}
}
