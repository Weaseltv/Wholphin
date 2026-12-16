package com.github.damontecres.wholphin.ui.detail.collection

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.LibraryDisplayInfoDao
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.filter.FilterValueOption
import com.github.damontecres.wholphin.data.filter.ItemFilterBy
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.GetItemsFilter
import com.github.damontecres.wholphin.data.model.LibraryDisplayInfo
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.BackdropService
import com.github.damontecres.wholphin.services.FavoriteWatchManager
import com.github.damontecres.wholphin.services.FilterOptionCache
import com.github.damontecres.wholphin.services.ImageUrlService
import com.github.damontecres.wholphin.services.JustWatchRowService
import com.github.damontecres.wholphin.services.KeyValueService
import com.github.damontecres.wholphin.services.MediaManagementService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.services.ServerReportService
import com.github.damontecres.wholphin.services.StreamingCollections
import com.github.damontecres.wholphin.services.StreamingQuickList
import com.github.damontecres.wholphin.services.StreamingQuickListService
import com.github.damontecres.wholphin.services.ThemeSongPlayer
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.services.deleteItem
import com.github.damontecres.wholphin.ui.SlimItemFields
import com.github.damontecres.wholphin.ui.collectLatestIn
import com.github.damontecres.wholphin.ui.components.ViewOptions
import com.github.damontecres.wholphin.ui.components.isKidOrUnknown
import com.github.damontecres.wholphin.ui.data.RowColumn
import com.github.damontecres.wholphin.ui.data.SortAndDirection
import com.github.damontecres.wholphin.ui.formatTypeName
import com.github.damontecres.wholphin.ui.launchDefault
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.showToast
import com.github.damontecres.wholphin.ui.toServerString
import com.github.damontecres.wholphin.ui.util.ResStringProvider
import com.github.damontecres.wholphin.util.ApiRequestPager
import com.github.damontecres.wholphin.util.ExceptionHandler
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.RequestPager
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel(assistedFactory = CollectionViewModel.Factory::class)
class CollectionViewModel
    @AssistedInject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val api: ApiClient,
        val serverRepository: ServerRepository,
        private val navigationManager: NavigationManager,
        private val preferencesService: UserPreferencesService,
        private val themeSongPlayer: ThemeSongPlayer,
        private val mediaManagementService: MediaManagementService,
        private val favoriteWatchManager: FavoriteWatchManager,
        private val backdropService: BackdropService,
        private val keyValueService: KeyValueService,
        private val libraryDisplayInfoDao: LibraryDisplayInfoDao,
        private val imageUrlService: ImageUrlService,
        val serverReportService: ServerReportService,
        private val filterOptionCache: FilterOptionCache,
        private val quickListService: StreamingQuickListService,
        private val justWatchRowService: JustWatchRowService,
        @Assisted private val itemId: UUID,
    ) : ViewModel() {
        @AssistedFactory
        interface Factory {
            fun create(itemId: UUID): CollectionViewModel
        }

        private val viewOptionsFlow =
            serverRepository.currentUserFlow
                .filterNotNull()
                .flatMapLatest {
                    keyValueService.get(it.id, VIEW_OPTIONS_KEY, CollectionViewOptions())
                }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(), CollectionViewOptions())

        private val displayChanges = Channel<LibraryDisplayInfo>(Channel.CONFLATED)
        private val sessionEpoch = serverRepository.sessionEpoch.value
        private var memberJob: Job? = null
        private val streamingConfirmed = CompletableDeferred<Boolean>()

        /** One complete adult ranking per button. Replacing this map also retires writers from an earlier visit. */
        @Volatile
        private var verifiedLists = ConcurrentHashMap<StreamingQuickList, VerifiedList>()

        // Main-thread lifecycle callbacks only. A page first created underneath a
        // different destination has already missed part of the visit.
        private var firstVisibleOpen = true

        /** A reply can outlive a type selection, but never a return from playback or another page. */
        private class VisitStatus {
            val changes = ConcurrentHashMap<UUID, UserItemDataDto>()
            val checked: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
        }

        @Volatile
        private var visitStatus = VisitStatus()

        private val _state = MutableStateFlow(CollectionState())
        val state: StateFlow<CollectionState> = _state

        init {
            addCloseable { release() }
            // A streaming collection's list is checked against the server's member count; asked for alongside the collection
            val opening =
                if (BuildConfig.FLAVOR == "weaselfin") {
                    serverRepository.currentUser?.id?.let { quickListService.opening(it, itemId) }
                } else {
                    null
                }
            if (opening != null) addCloseable(opening)
            // Get global per-user view options for collections
            viewOptionsFlow.collectLatestIn(viewModelScope) { viewOptions ->
                Timber.v("Updated viewOptions")
                _state.update {
                    it.copy(
                        viewOptions =
                            if (it.isStreaming) {
                                StreamingViewOptions
                            } else {
                                // Navigating the grid never swaps the header for the focused card, like library pages
                                viewOptions.copy(cardViewOptions = viewOptions.cardViewOptions.copy(showDetails = false))
                            },
                    )
                }
            }
            viewModelScope.launchIO {
                for (choice in displayChanges) {
                    if (sessionEpoch != serverRepository.sessionEpoch.value) break
                    try {
                        libraryDisplayInfoDao.saveItem(choice)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.w(ex, "Could not remember collection settings")
                    }
                }
            }
            val trace = PerfTrace.token()
            val clicked =
                (navigationManager.backStack.lastOrNull() as? Destination.MediaItem)
                    ?.openingCard
                    ?.takeIf { it.id == itemId && !isKidOrUnknown(serverRepository.currentUser) }
            viewModelScope.launchIO {
                try {
                    val user = serverRepository.currentUser
                    if (sessionEpoch != serverRepository.sessionEpoch.value) return@launchIO
                    val earlyService =
                        clicked?.takeIf {
                            BuildConfig.FLAVOR == "weaselfin" && !isKidOrUnknown(user) &&
                                StreamingCollections.isStreamingCollection(it.data)
                        }
                    val details =
                        async {
                            PerfTrace.stage("collection_metadata_start", trace)
                            runCatching {
                                if (earlyService != null && user != null && PerfFeatures.streaming) {
                                    PerfTrace.stage("streaming_header_start", trace)
                                    streamingHeader(user.id)
                                } else {
                                    api.userLibraryApi
                                        .getItem(itemId = itemId, userId = user?.id)
                                        .content
                                        .let { BaseItem(it, false) }
                                }
                            }
                        }
                    val preferences = user?.let { libraryDisplayInfoDao.getItem(it, itemId) }
                    if (sessionEpoch != serverRepository.sessionEpoch.value) return@launchIO
                    if (preferences != null) {
                        _state.update { it.copy(itemFilter = preferences.filter, sortAndDirection = preferences.sortAndDirection) }
                    }
                    // Only a just-selected adult service tile can start a list before the parent response.
                    // Deep links, restored pages and restricted profiles always resolve metadata first.
                    if (earlyService != null) {
                        // The tile's aggregate count can include episodes outside the Movies/Shows list.
                        val preview =
                            if (PerfFeatures.streaming) {
                                earlyService.copy(
                                    data = earlyService.data.copy(childCount = null),
                                )
                            } else {
                                earlyService
                            }
                        _state.update {
                            it.copy(
                                collection = preview,
                                viewOptions = StreamingViewOptions,
                                quickList = StreamingQuickList.NEW,
                                sortAndDirection =
                                    if (it.sortAndDirection.sort ==
                                        ItemSortBy.DEFAULT
                                    ) {
                                        StreamingDefaultSort
                                    } else {
                                        it.sortAndDirection
                                    },
                            )
                        }
                        memberJob = listenForStateUpdates()
                    }
                    val collection = details.await().getOrThrow()
                    if (sessionEpoch != serverRepository.sessionEpoch.value) return@launchIO
                    val confirmed = BuildConfig.FLAVOR == "weaselfin" && StreamingCollections.isStreamingCollection(collection.data)
                    PerfTrace.stage("collection_metadata_ready", trace)
                    val sameService = earlyService != null && confirmed
                    if (!sameService) memberJob?.cancel()
                    if (!confirmed) opening?.close()
                    // Speed plan step 4 (2026-11): the page no longer waits for the backdrop, which pauses 500 ms and then
                    // works out its colours. It arrives on its own, as it does on Home
                    // Step 5: and without the half-second pause meant for moving across cards
                    viewModelScope.launchIO { backdropService.submit(collection, pauseFirst = false) }
                    val logoImageUrl =
                        if (ImageType.LOGO in collection.data.imageTags.orEmpty()) {
                            imageUrlService.getItemImageUrl(collection, ImageType.LOGO)
                        } else {
                            null
                        }
                    _state.update {
                        val streaming =
                            BuildConfig.FLAVOR == "weaselfin" &&
                                StreamingCollections.isStreamingCollection(collection.data)
                        it.copy(
                            collection = collection,
                            logoImageUrl = logoImageUrl,
                            viewOptions =
                                if (streaming) {
                                    StreamingViewOptions
                                } else if (earlyService != null) {
                                    val options = viewOptionsFlow.value
                                    options.copy(cardViewOptions = options.cardViewOptions.copy(showDetails = false))
                                } else {
                                    it.viewOptions
                                },
                            sortAndDirection =
                                if (streaming && it.sortAndDirection.sort == ItemSortBy.DEFAULT) {
                                    StreamingDefaultSort
                                } else if (!streaming && earlyService != null) {
                                    preferences?.sortAndDirection ?: CollectionState().sortAndDirection
                                } else {
                                    it.sortAndDirection
                                },
                            quickList =
                                if (sameService) {
                                    it.quickList
                                } else if (streaming) {
                                    StreamingQuickList.NEW
                                } else {
                                    null
                                },
                            quickListLoading = if (sameService) it.quickListLoading else null,
                            items = if (sameService) it.items else emptyList(),
                            loadingState = if (sameService) it.loadingState else LoadingState.Loading,
                        )
                    }
                    // A collector released here can now update the verified header's member count.
                    streamingConfirmed.complete(confirmed)
                    if (state.value.isStreaming) {
                        serverRepository.currentUser?.id?.let { userId ->
                            viewModelScope.launchIO {
                                // The server says which lists this service has (owner, 2026-10-16)
                                val justWatch = justWatchRowService.serviceLists(userId, collection.id, collection.name)
                                if (sessionEpoch == serverRepository.sessionEpoch.value) {
                                    _state.update { it.copy(justWatch = justWatch) }
                                    quickListService.prefetch(userId, justWatch)
                                }
                            }
                        }
                    }
                    if (!sameService) memberJob = listenForStateUpdates()
                    themeSongPlayer.playThemeFor(itemId)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    memberJob?.cancel()
                    streamingConfirmed.complete(false)
                    opening?.close()
                    if (sessionEpoch != serverRepository.sessionEpoch.value) return@launchIO
                    Timber.e(ex, "Error getting collection %s", itemId)
                    _state.update {
                        it.copy(
                            collection = null,
                            items = emptyList(),
                            separateItems = emptyMap(),
                            loadingState = LoadingState.Error(ex),
                        )
                    }
                } finally {
                    // Every early return (including a switch during the header read) releases waiters.
                    if (!streamingConfirmed.isCompleted) {
                        memberJob?.cancel()
                        streamingConfirmed.complete(false)
                        opening?.close()
                    }
                    if (sessionEpoch != serverRepository.sessionEpoch.value) _state.value = CollectionState()
                }
            }
        }

        /**
         * Limit the signed-in viewer's tagged listing to the selected box set. Recheck both
         * identity and the returned tag even if a server ignores one of the query parameters.
         * The separate member request also checks this parent and supplies the typed total.
         */
        private suspend fun streamingHeader(userId: UUID): BaseItem {
            val request =
                GetItemsRequest(
                    userId = userId,
                    includeItemTypes = listOf(BaseItemKind.BOX_SET),
                    ids = listOf(itemId),
                    recursive = true,
                    tags = listOf(StreamingCollections.TAG),
                    fields =
                        listOf(
                            ItemFields.TAGS,
                            ItemFields.OVERVIEW,
                            ItemFields.SORT_NAME,
                            ItemFields.ETAG,
                            ItemFields.PROVIDER_IDS,
                            ItemFields.GENRES,
                            ItemFields.TAGLINES,
                        ),
                    enableUserData = false,
                    enableTotalRecordCount = false,
                )
            val targeted = GetItemsRequestHandler.execute(api, request).content.items
            val listing =
                if (targeted.isEmpty()) {
                    // Some servers do not combine tags and ids. Only a successful empty response
                    // can fall back to the viewer's original tagged listing. Never retry a denial.
                    currentCoroutineContext().ensureActive()
                    if (sessionEpoch != serverRepository.sessionEpoch.value || serverRepository.currentUser?.id != userId) {
                        throw CancellationException()
                    }
                    PerfTrace.stage("streaming_header_fallback")
                    GetItemsRequestHandler.execute(api, request.copy(ids = null)).content.items
                } else {
                    targeted
                }
            val checked = listing.singleOrNull { it.id == itemId && StreamingCollections.isStreamingCollection(it) }
            if (checked != null) return BaseItem(checked.copy(childCount = null), false)

            // A service may have become an ordinary collection. Resolve its actions normally.
            // Never use an absent streaming row as evidence of permission to open a saved list.
            currentCoroutineContext().ensureActive()
            if (sessionEpoch != serverRepository.sessionEpoch.value || serverRepository.currentUser?.id != userId) {
                throw CancellationException()
            }
            val full = api.userLibraryApi.getItem(itemId = itemId, userId = userId).content
            if (full.id != itemId || StreamingCollections.isStreamingCollection(full)) throw InvalidStatusException(404)
            return BaseItem(full, false)
        }

        fun release() {
            themeSongPlayer.stop()
        }

        /**
         * Collects on [state] and fetches data when needed
         */
        private fun listenForStateUpdates() =
            viewModelScope.launchDefault {
                state
                    .map {
                        DataKey(
                            it.sortAndDirection,
                            it.itemFilter,
                            it.viewOptions.separateTypes,
                            it.quickList,
                        )
                    }.distinctUntilChanged()
                    .collectLatest { (sort, filter, separateTypes, quickList) ->
                        recheckJob?.cancel()
                        try {
                            updateData(sort, filter, separateTypes, quickList)
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            // A denial, stale session or failed load: no type button may show the kept list after it
                            verifiedLists = ConcurrentHashMap()
                            Timber.e(
                                ex,
                                "Error fetching data for collection %s",
                                itemId,
                            )
                            currentCoroutineContext().ensureActive()
                            _state.update {
                                if (sessionEpoch == serverRepository.sessionEpoch.value && it.itemFilter == filter &&
                                    it.sortAndDirection == sort && it.quickList == quickList &&
                                    it.viewOptions.separateTypes == separateTypes
                                ) {
                                    it.copy(
                                        items = emptyList(),
                                        separateItems = emptyMap(),
                                        quickListLoading = null,
                                        loadingState = LoadingState.Error(ex),
                                    )
                                } else {
                                    it
                                }
                            }
                        }
                    }
            }

        private suspend fun updateData(
            sort: SortAndDirection,
            filter: GetItemsFilter,
            separateTypes: Boolean,
            quickList: StreamingQuickList?,
        ) {
            val job = currentCoroutineContext()[Job]
            val userId = serverRepository.currentUser?.id

            fun current(value: CollectionState) =
                job?.isActive != false && serverRepository.currentUser?.id == userId &&
                    sessionEpoch == serverRepository.sessionEpoch.value && value.itemFilter == filter &&
                    value.quickList == quickList && value.sortAndDirection == sort && value.viewOptions.separateTypes == separateTypes

            Timber.d("Begin updateData for %s", itemId)
            // NEW with filters beyond the type buttons uses the server's sorted list instead
            val local = quickListService.canFilterLocally(filter)
            val useQuickList = quickList != null && state.value.isStreaming && (quickList != StreamingQuickList.NEW || local)
            if (!local) delay(110)
            if (!current(state.value)) return
            val visit = verifiedLists
            val whole = PerfFeatures.streaming && local && !separateTypes && !isKidOrUnknown(serverRepository.currentUser)
            val selected = state.value
            if (useQuickList && whole && selected.loadingState == LoadingState.Success) {
                val ready = localSelection(selected, filter, quickList)
                if (ready != null && sameTitles(selected.items, ready.items)) {
                    // The button already published this exact selection. Only newly visible statuses need work.
                    if (current(state.value)) recheckStatus()
                    return
                }
            }
            if (useQuickList && quickList == StreamingQuickList.NEW && userId != null) {
                // Show the newest titles as each page arrives instead of waiting for all of them
                var shown = false
                val trace = PerfTrace.token()
                val types = filter.includeItemTypes
                // An adult's whole list comes back and the type buttons narrow it here, so the next button needs no
                // round trip ([localSelection]). A kid session's visibility lookups stay limited to the chosen type.
                val serviceTypes = if (whole) null else types.takeIf { PerfFeatures.streaming }
                // A local filter keeps the grid and the selected button in place until the next
                // permitted list is ready. Don't issue a separate binding pass for a loading flag.
                if (!PerfFeatures.streaming || state.value.loadingState != LoadingState.Success) {
                    _state.update { if (current(it)) it.copy(quickListLoading = quickList) else it }
                }
                quickListService.newest(userId, itemId, serviceTypes).collect { progress ->
                    if (progress.items.isEmpty() && !progress.complete) return@collect
                    // A clicked tile can overlap work with access verification, never bypass it.
                    if (!streamingConfirmed.await() || !current(state.value)) return@collect
                    val list = if (whole) verified(visit, quickList, progress, userId) else null
                    val items =
                        when {
                            list != null -> withStatus(list.selected(types))
                            (whole || !PerfFeatures.streaming) && !types.isNullOrEmpty() -> progress.items.filter { it.type in types }
                            else -> progress.items
                        }
                    if (PerfFeatures.benchmark && trace == PerfTrace.token() && current(state.value)) {
                        PerfTrace.streamingPublication?.invoke(items)
                    }
                    PerfTrace.stage("streaming_publish", trace)
                    _state.update {
                        if (current(it)) {
                            shown = shown || items.isNotEmpty() || progress.complete
                            // A type button already showed these titles from the verified list: keep that list, so the
                            // grid is neither bound again nor moved
                            val same = it.loadingState == LoadingState.Success && sameTitles(it.items, items)
                            it.copy(
                                collection = it.countedHeader(progress.memberTotal),
                                items = if (same) it.items else items,
                                loadingState = LoadingState.Success,
                                quickListLoading = if (progress.complete) null else it.quickListLoading,
                            )
                        } else {
                            it
                        }
                    }
                }
                if (!streamingConfirmed.await() || !current(state.value)) return
                _state.update { if (current(it)) it.copy(quickListLoading = null) else it }
                // A validated empty result is final. A second pass could disagree with this list.
                if (shown) {
                    recheckStatus()
                    return
                }
            } else if (useQuickList) {
                // An instant selection already returned above. Signal a genuine reload beside the button.
                _state.update { if (current(it)) it.copy(quickListLoading = quickList) else it }
                if (!streamingConfirmed.await() || !current(state.value)) return
                val result =
                    try {
                        fetchQuickList(quickList, if (whole) GetItemsFilter() else filter)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        // A denial, stale session or rate limit must never trigger a second request.
                        verifiedLists = ConcurrentHashMap()
                        if (generateSequence<Throwable>(ex) { it.cause }.take(8).any {
                                (it is InvalidStatusException && it.status in 400..499) ||
                                    it is KidContentGuard.StaleSessionException || it is javax.net.ssl.SSLException ||
                                    it is StreamingQuickListService.StaleSessionException
                            } || sessionEpoch != serverRepository.sessionEpoch.value
                        ) {
                            throw ex
                        }
                        if (!current(state.value)) return
                        // For an unavailable ranking, the normal sorted list remains useful.
                        Timber.e(ex, "Error fetching %s for collection %s", quickList, itemId)
                        showToast(context, context.getString(R.string.quick_list_error, context.getString(quickList.title)))
                        _state.update { if (current(it)) it.copy(quickList = null, quickListLoading = null) else it }
                        return
                    }
                if (!current(state.value)) return
                val types = filter.includeItemTypes
                val list = if (whole && userId != null) verified(visit, quickList, result, userId) else null
                val items =
                    when {
                        list != null -> withStatus(list.selected(types))
                        whole && !types.isNullOrEmpty() -> result.items.filter { it.type in types }
                        else -> result.items
                    }
                // Only show a list that's still the one selected
                _state.update {
                    if (current(it)) {
                        it.copy(
                            collection = it.countedHeader(result.memberTotal),
                            items = items.limited(quickList),
                            loadingState = LoadingState.Success,
                            quickListLoading = null,
                        )
                    } else {
                        it
                    }
                }
                if (current(state.value)) recheckStatus()
                return
            }
            if (!current(state.value) || (state.value.isStreaming && !streamingConfirmed.await())) return
            _state.update {
                if (!current(it)) return@update it
                it.copy(
                    loadingState = LoadingState.Loading,
                    items = emptyList(),
                    separateItems = emptyMap(),
                    quickListLoading = null,
                )
            }
            if (!separateTypes) {
                val types = if (state.value.isStreaming) StreamingCollections.types else typesInCollection
                val result = fetchItems(sort, filter, types)
                _state.update { if (current(it)) it.copy(items = result) else it }
            } else {
                supervisorScope {
                    // One row per type the ALL / MOVIES / SHOWS choice allows
                    val rowTypes =
                        filter.includeItemTypes
                            ?.takeIf { it.isNotEmpty() }
                            ?.let { chosen -> typesInCollection.filter { it in chosen } }
                            ?: typesInCollection
                    _state.update {
                        if (!current(it)) return@update it
                        it.copy(
                            separateItems =
                                rowTypes.associateWith { type ->
                                    HomeRowLoadingState.Loading(ResStringProvider(formatTypeName(type)))
                                },
                        )
                    }
                    rowTypes.forEach { type ->
                        launch(WholphinDispatchers.IO) {
                            val title = ResStringProvider(formatTypeName(type))
                            val result =
                                try {
                                    HomeRowLoadingState.Success(title, fetchItems(sort, filter, listOf(type)), showViewMore = false)
                                } catch (ex: CancellationException) {
                                    throw ex
                                } catch (ex: Exception) {
                                    HomeRowLoadingState.Error(title, exception = ex)
                                }
                            ensureActive()
                            _state.update {
                                if (!current(it)) return@update it
                                val rows = it.separateItems + (type to result)
                                val ready = result is HomeRowLoadingState.Success && result.items.isNotEmpty()
                                it.copy(separateItems = rows, loadingState = if (ready) LoadingState.Success else it.loadingState)
                            }
                        }
                    }
                }
            }
            _state.update { if (current(it)) it.copy(loadingState = LoadingState.Success) else it }
            Timber.d("End updateData for %s", itemId)
        }

        private fun CollectionState.countedHeader(total: Int?): BaseItem? {
            val header = collection ?: return null
            if (!PerfFeatures.streaming || total == null || header.data.childCount == total ||
                isKidOrUnknown(serverRepository.currentUser)
            ) {
                return header
            }
            return header.copy(data = header.data.copy(childCount = total))
        }

        /** Partition each unfiltered ranking once, off the main thread, after the service has checked access. */
        private fun verified(
            visit: ConcurrentHashMap<StreamingQuickList, VerifiedList>,
            quickList: StreamingQuickList,
            progress: StreamingQuickListService.Progress,
            userId: UUID,
        ): VerifiedList? {
            val total = progress.memberTotal ?: return null
            val reusable = progress.reusable ?: return null
            val user = serverRepository.currentUser
            if (!progress.complete || user?.id != userId || isKidOrUnknown(user) ||
                sessionEpoch != serverRepository.sessionEpoch.value || !reusable()
            ) {
                return null
            }
            return VerifiedList(userId, progress.items, total, quickList, reusable).also { visit[quickList] = it }
        }

        /** Both the collection load and the exact saved ranking must still be current. */
        private fun localSelection(
            current: CollectionState,
            filter: GetItemsFilter,
            quickList: StreamingQuickList?,
        ): LocalSelection? {
            if (!PerfFeatures.streaming || quickList == null || !current.isStreaming ||
                current.loadingState is LoadingState.Error ||
                current.viewOptions.separateTypes || !quickListService.canFilterLocally(filter)
            ) {
                return null
            }
            if (!streamingConfirmed.isCompleted || !streamingConfirmed.getCompleted()) {
                PerfTrace.stage("streaming_pick_unconfirmed")
                return null
            }
            val visit = verifiedLists
            val list =
                visit[quickList] ?: run {
                    PerfTrace.stage("streaming_pick_no_list")
                    return null
                }
            val user = serverRepository.currentUser
            if (user == null || user.id != list.userId || isKidOrUnknown(user) || sessionEpoch != serverRepository.sessionEpoch.value) {
                PerfTrace.stage("streaming_pick_session")
                visit.clear()
                return null
            }
            if (!list.reusable()) {
                visit.remove(quickList, list)
                return null
            }
            return LocalSelection(withStatus(list.selected(filter.includeItemTypes)), list.total)
        }

        private fun CollectionState.showing(selection: LocalSelection): CollectionState =
            copy(
                collection = countedHeader(selection.total),
                items = selection.items,
                loadingState = LoadingState.Success,
                quickListLoading = null,
            )

        /** [items] with the status answers this page got since it became active. */
        private fun withStatus(items: List<BaseItem>): List<BaseItem> {
            val statusChanges = visitStatus.changes
            if (statusChanges.isEmpty() || items.isEmpty()) return items
            val changes = HashMap(statusChanges)
            return items.map { item -> changes[item.id]?.let { item.withUserData(it) } ?: item }
        }

        /** The collection's members in [quickList] order, honoring [filter]. */
        private suspend fun fetchQuickList(
            quickList: StreamingQuickList,
            filter: GetItemsFilter,
        ): StreamingQuickListService.Progress {
            val userId = serverRepository.currentUser?.id ?: throw CancellationException()
            val justWatch = state.value.justWatch
            if (quickListService.canFilterLocally(filter)) {
                return quickListService.rankedProgress(userId, itemId, justWatch, quickList, filter)
            }
            // Other filters need the server: rank the members, then fetch them with the filter
            val ranked = quickListService.rankedProgress(userId, itemId, justWatch, quickList, GetItemsFilter())
            val ids = ranked.items.map { it.id }
            val items = mutableListOf<BaseItem>()
            val topTen = quickList == StreamingQuickList.TOP_10
            val chunks = ids.chunked(if (topTen) 20 else QUICK_LIST_CHUNK)
            for (batch in chunks.chunked(if (topTen) 1 else 2)) {
                val byId =
                    coroutineScope {
                        batch
                            .map { chunk ->
                                async(WholphinDispatchers.IO) {
                                    val request =
                                        createGetItemsRequest(null, filter, StreamingCollections.types)
                                            .copy(parentId = null, ids = chunk, enableTotalRecordCount = false)
                                    GetItemsRequestHandler.execute(api, request).content.items
                                }
                            }.awaitAll()
                            .flatten()
                            .associateBy { it.id }
                    }
                currentCoroutineContext().ensureActive()
                batch.flatten().mapNotNullTo(items) { id -> byId[id]?.let { BaseItem(it, true) } }
                if (topTen && items.size >= 10) break
                if (items.isNotEmpty()) {
                    val prefix = items.toList()
                    _state.update {
                        if (sessionEpoch == serverRepository.sessionEpoch.value && it.quickList == quickList && it.itemFilter == filter) {
                            it.copy(collection = it.countedHeader(ranked.memberTotal), items = prefix, loadingState = LoadingState.Success)
                        } else {
                            it
                        }
                    }
                }
            }
            return ranked.copy(items = items, reusable = null)
        }

        private suspend fun fetchItems(
            sort: SortAndDirection?,
            filter: GetItemsFilter?,
            types: List<BaseItemKind>,
        ): ApiRequestPager<GetItemsRequest> {
            val request = createGetItemsRequest(sort, filter, types)
            val useSeriesForPrimary = !state.value.viewOptions.separateTypes
            return ApiRequestPager(
                api,
                request,
                GetItemsRequestHandler,
                viewModelScope,
                useSeriesForPrimary = useSeriesForPrimary,
            ).init()
        }

        private fun createGetItemsRequest(
            sort: SortAndDirection?,
            filter: GetItemsFilter?,
            types: List<BaseItemKind>,
        ): GetItemsRequest {
            val includeItemTypes: List<BaseItemKind>?
            val excludeItemTypes: List<BaseItemKind>?
            // Workaround for https://github.com/jellyfin/jellyfin/issues/16454
            if (types.size == 1 && types.first() == BaseItemKind.BOX_SET) {
                includeItemTypes = null
                excludeItemTypes =
                    BaseItemKind.entries
                        .toMutableList()
                        .apply { remove(BaseItemKind.BOX_SET) }
            } else {
                includeItemTypes = types
                excludeItemTypes = null
            }
            val request =
                GetItemsRequest(
                    userId = serverRepository.currentUser?.id,
                    parentId = itemId,
                    includeItemTypes = includeItemTypes,
                    excludeItemTypes = excludeItemTypes,
                    recursive = false,
                    sortBy = sort?.let { listOf(sort.sort) },
                    sortOrder = sort?.let { listOf(sort.direction) },
                    fields = SlimItemFields,
                ).let {
                    val filtered = filter?.applyTo(it, false) ?: it
                    if (state.value.isStreaming) {
                        val allowedTypes = StreamingCollections.types
                        filtered.copy(
                            userId = requireNotNull(serverRepository.currentUser).id,
                            includeItemTypes =
                                filter
                                    ?.includeItemTypes
                                    ?.filter { it in allowedTypes }
                                    ?.takeIf { it.isNotEmpty() } ?: allowedTypes,
                        )
                    } else {
                        // ALL / MOVIES / SHOWS narrow the collection's own types
                        val chosen = filter?.includeItemTypes?.takeIf { it.isNotEmpty() }
                        if (chosen == null) {
                            filtered
                        } else {
                            filtered.copy(includeItemTypes = types.filter { it in chosen }.ifEmpty { chosen })
                        }
                    }
                }
            return request
        }

        /** Show the [quickList] ranking, or the normal sorted collection when null or tapped again. */
        fun changeQuickList(quickList: StreamingQuickList?) {
            // Pressing the selected list again goes back to NEW, the default
            _state.update {
                val choice = if (quickList == it.quickList) StreamingQuickList.NEW else quickList
                if (choice == it.quickList) return@update it
                // Previously verified lists need no loading pass.
                val ready = localSelection(it, it.itemFilter, choice)
                if (ready != null) {
                    it.showing(ready).copy(quickList = choice)
                } else {
                    it.copy(quickList = choice, loadingState = LoadingState.Loading)
                }
            }
        }

        fun changeSort(sortAndDirection: SortAndDirection) {
            if (state.value.quickList == null && sortAndDirection == state.value.sortAndDirection) return
            _state.update { it.copy(quickList = null, sortAndDirection = sortAndDirection, loadingState = LoadingState.Loading) }
            rememberSelection()
        }

        fun changeFilter(filter: GetItemsFilter) {
            if (state.value.itemFilter == filter) return
            if (state.value.isStreaming && !PerfFeatures.benchmark) PerfTrace.begin("streaming_filter")
            val trace = PerfTrace.token()?.takeIf { state.value.isStreaming }
            var selectedLocally = false
            _state.update {
                // A type button on a verified list: the filter and its titles change together, so the page binds
                // once, in this frame, and focus stays on the button
                val ready = localSelection(it, filter, it.quickList)
                selectedLocally = ready != null
                if (ready != null) return@update it.showing(ready).copy(itemFilter = filter)
                val local = it.quickList != null && quickListService.canFilterLocally(filter)
                it.copy(itemFilter = filter, loadingState = if (local) it.loadingState else LoadingState.Loading)
            }
            if (trace != null) PerfTrace.stage(if (selectedLocally) "streaming_local_pick" else "streaming_service_pick", trace)
            rememberSelection()
        }

        private fun rememberSelection() {
            val user = serverRepository.currentUser ?: return
            val current = state.value
            displayChanges.trySend(
                LibraryDisplayInfo(
                    user,
                    itemId,
                    current.sortAndDirection.sort,
                    current.sortAndDirection.direction,
                    current.itemFilter,
                    null,
                ),
            )
        }

        fun changeViewOptions(viewOptions: CollectionViewOptions) {
            viewModelScope.launchIO {
                if (!viewOptions.cardViewOptions.showDetails) {
                    val collection = state.value.collection
                    if (collection != null) {
                        backdropService.submit(collection)
                    } else {
                        backdropService.clearBackdrop()
                    }
                }
                serverRepository.currentUser?.id?.let { userId ->
                    keyValueService.save(userId, VIEW_OPTIONS_KEY, viewOptions)
                }
            }
        }

        suspend fun getPossibleFilterValues(filterOption: ItemFilterBy<*>): List<FilterValueOption> =
            filterOptionCache.getFilterOptionValues(
                itemId,
                filterOption,
            )

        suspend fun letterPosition(letter: Char): Int =
            withContext(WholphinDispatchers.IO) {
                val current = state.value
                val types = if (current.isStreaming) StreamingCollections.types else typesInCollection
                GetItemsRequestHandler.countBeforeLetter(
                    api,
                    createGetItemsRequest(current.sortAndDirection, current.itemFilter, types),
                    letter,
                )
            }

        fun navigateTo(destination: Destination) {
            release()
            navigationManager.navigateTo(destination)
        }

        /**
         * Navigate to a random item in this collection, honoring the current filter
         */
        fun onClickRandom() {
            viewModelScope.launchIO {
                try {
                    val types = if (state.value.isStreaming) StreamingCollections.types else typesInCollection
                    val request =
                        createGetItemsRequest(
                            sort = SortAndDirection(ItemSortBy.RANDOM, SortOrder.ASCENDING),
                            filter = state.value.itemFilter,
                            types = types,
                        ).copy(limit = 1)
                    val random =
                        GetItemsRequestHandler
                            .execute(api, request)
                            .content.items
                            .firstOrNull()
                            ?.let { BaseItem(it, false) }
                    Timber.d("Got random item: %s", random?.id)
                    random?.let { navigateTo(it.destination()) }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.e(ex, "Error getting random")
                    showToast(context, "Error: ${ex.localizedMessage}")
                }
            }
        }

        fun setWatched(
            itemId: UUID,
            played: Boolean,
            position: RowColumn?,
        ) = viewModelScope.launch(WholphinDispatchers.IO + ExceptionHandler()) {
            val userData = favoriteWatchManager.setWatched(itemId, played)
            onUserDataChanged(itemId, userData, position)
        }

        fun setFavorite(
            itemId: UUID,
            favorite: Boolean,
            position: RowColumn?,
        ) = viewModelScope.launch(ExceptionHandler() + WholphinDispatchers.IO) {
            val userData = favoriteWatchManager.setFavorite(itemId, favorite)
            onUserDataChanged(itemId, userData, position)
        }

        fun pageInactive() {
            firstVisibleOpen = false
        }

        /** On return retire lists and status overlays, including answers from before playback or a title edit. */
        fun pageActive() {
            if (firstVisibleOpen) {
                firstVisibleOpen = false
                // updateData checks visible statuses on the first load, even if the fragment
                // hasn't resumed yet. Keep that visit's verified lists and the check in flight.
                if (PerfFeatures.streaming) {
                    PerfTrace.stage("collection_first_active")
                    return
                }
            }
            PerfTrace.stage("collection_returned")
            if (verifiedLists.isNotEmpty() || state.value.loadingState == LoadingState.Success) {
                verifiedLists = ConcurrentHashMap()
                PerfTrace.stage("streaming_lists_retired")
            }
            recheckJob?.cancel()
            visitStatus = VisitStatus()
            recheckStatus()
        }

        /** The grid's focused position, for [recheckStatus] */
        var focusedPosition = 0

        private var recheckJob: Job? = null

        /**
         * A streaming list (NEW, Popular, Trending, Top 10) comes from a saved snapshot up to a day old, so a title's
         * watched or favourite status can be out of date: watched since, marked on another TV, or a show whose episodes
         * were added (owner, 2026-11-25). Ask the server for the status of the titles around [focusedPosition], by id
         * (quick for the server, unlike the whole collection), and update the cards whose status changed. Runs when the
         * list is shown and when the page comes back into view; the list itself shows at once, without waiting.
         */
        fun recheckStatus() {
            val current = state.value
            if (sessionEpoch != serverRepository.sessionEpoch.value || !current.isStreaming ||
                current.items is ApiRequestPager<*> || current.items.isEmpty()
            ) {
                return
            }
            val userId = serverRepository.currentUser?.id ?: return
            val from = (focusedPosition - RECHECK_BEFORE).coerceIn(0, current.items.size)
            val to = (focusedPosition + RECHECK_AFTER).coerceIn(from, current.items.size)
            val visit = visitStatus
            // Titles already asked about since the page became active keep that answer: a type button shows many of
            // the same titles again, and asking again would only repeat the request
            val shown =
                current.items
                    .subList(from, to)
                    .filterNotNull()
                    .filter { it.id !in visit.checked }
                    .associateBy { it.id }
            if (shown.isEmpty()) return
            recheckJob?.cancel()
            recheckJob =
                viewModelScope.launchIO {
                    try {
                        val request =
                            GetItemsRequest(
                                userId = userId,
                                ids = shown.keys,
                                enableImages = false,
                                enableTotalRecordCount = false,
                            )
                        val since = quickListService.statusRevision()
                        val before = shown.keys.associateWith { visit.changes[it] }
                        val fresh = GetItemsRequestHandler.execute(api, request).content.items
                        currentCoroutineContext().ensureActive()
                        if (sessionEpoch != serverRepository.sessionEpoch.value || serverRepository.currentUser?.id != userId) {
                            return@launchIO
                        }
                        if (visit !== visitStatus) return@launchIO
                        val changed =
                            fresh
                                .mapNotNull { dto ->
                                    val userData = dto.userData ?: return@mapNotNull null
                                    val old = shown[dto.id] ?: return@mapNotNull null
                                    if (visit.changes[dto.id] !== before[dto.id]) return@mapNotNull null
                                    if (old.data.userData.cardStatus() == userData.cardStatus()) null else dto.id to userData
                                }.toMap()
                        if (changed.isEmpty()) {
                            visit.checked.addAll(shown.keys)
                            return@launchIO
                        }
                        Timber.d("Re-check: %s of %s titles changed status", changed.size, shown.size)
                        val accepted = quickListService.statusRechecked(userId, changed, since, sessionEpoch)
                        if (visit !== visitStatus || sessionEpoch != serverRepository.sessionEpoch.value ||
                            serverRepository.currentUser?.id != userId
                        ) {
                            return@launchIO
                        }
                        // A type change can cancel this job after the service committed the reply.
                        // Finish the same visit's overlay before suppressing repeat lookups.
                        accepted.forEach { (id, data) ->
                            visit.changes.compute(id) { _, latest -> if (latest === before[id]) data else latest }
                        }
                        visit.checked.addAll(shown.keys)
                        if (accepted.isEmpty()) return@launchIO
                        _state.update { s ->
                            if (visit !== visitStatus || sessionEpoch != serverRepository.sessionEpoch.value ||
                                serverRepository.currentUser?.id != userId || !s.isStreaming ||
                                s.items is ApiRequestPager<*> || s.items.none { it != null && it.id in accepted }
                            ) {
                                return@update s
                            }
                            // An edit to one card replaces the list. Apply the other answers by ID
                            // to whichever of those titles are still shown, preserving newer edits.
                            s.copy(
                                items =
                                    s.items.map { item ->
                                        if (item == null || item.id !in accepted) return@map item
                                        visit.changes[item.id]?.let { item.withUserData(it) } ?: item
                                    },
                            )
                        }
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.w(ex, "Couldn't re-check the titles' status")
                    }
                }
        }

        private suspend fun onUserDataChanged(
            itemId: UUID,
            userData: UserItemDataDto,
            position: RowColumn?,
        ) {
            val current = state.value
            if (itemId == current.collection?.id) {
                refreshCollection()
            } else if (current.items !is ApiRequestPager<*> && !current.viewOptions.separateTypes) {
                // A streaming list (NEW, Popular, Trending, Top 10) is a plain list with no page to fetch again: show the
                // server's answer on the card. Until 2026-11-25 nothing changed, so "Mark as unwatched" seemed to do nothing
                if (current.isStreaming && sessionEpoch == serverRepository.sessionEpoch.value) visitStatus.changes[itemId] = userData
                _state.update { s ->
                    if (s.items is ApiRequestPager<*> || s.viewOptions.separateTypes) {
                        s
                    } else {
                        s.copy(items = s.items.map { if (it != null && it.id == itemId) it.withUserData(userData) else it })
                    }
                }
            } else if (position != null) {
                refreshItem(itemId, position, false)
            }
        }

        private fun refreshCollection() {
            viewModelScope.launchDefault {
                val collection =
                    api.userLibraryApi
                        .getItem(itemId)
                        .content
                        .let { BaseItem(it, false) }
                _state.update { it.copy(collection = collection) }
            }
        }

        fun canDelete(
            item: BaseItem,
            appPreferences: AppPreferences,
        ): Boolean = mediaManagementService.canDelete(item, appPreferences)

        fun deleteItem(
            item: BaseItem,
            position: RowColumn?,
        ) {
            deleteItem(context, mediaManagementService, item) {
                viewModelScope.launchIO {
                    if (position != null) {
                        refreshItem(itemId, position, true)
                    }
                }
            }
        }

        private suspend fun refreshItem(
            itemId: UUID,
            position: RowColumn,
            isDelete: Boolean,
        ) {
            state.value.let { state ->
                val items =
                    if (state.viewOptions.separateTypes) {
                        val key =
                            state.separateItems.keys
                                .toList()
                                .getOrNull(position.row)
                        (state.separateItems[key] as? HomeRowLoadingState.Success)?.items as? ApiRequestPager<*>
                    } else {
                        state.items as? ApiRequestPager<*>
                    }
                if (isDelete) {
                    items?.refreshPagesAfter(position.column)
                } else {
                    items?.refreshItem(position.column, itemId)
                }
            }
        }

        fun updateBackdrop(item: BaseItem) {
            viewModelScope.launchDefault {
                val collection = state.value.collection
                if (item.id == collection?.id) {
                    // Always show the collection's backdrop if requested
                    backdropService.submit(collection, pauseFirst = false)
                } else if (state.value.viewOptions.cardViewOptions.showDetails) {
                    backdropService.submit(item)
                } else {
                    backdropService.clearBackdrop()
                }
            }
        }

        companion object {
            val typesInCollection =
                listOf(
                    BaseItemKind.MOVIE,
                    BaseItemKind.SERIES,
                    BaseItemKind.EPISODE,
                    BaseItemKind.VIDEO,
                    BaseItemKind.BOX_SET,
                    BaseItemKind.MUSIC_VIDEO,
                )

            const val VIEW_OPTIONS_KEY = "CollectionViewOptions"
        }
    }

data class CollectionState(
    val loadingState: LoadingState = LoadingState.Pending,
    val collection: BaseItem? = null,
    val sortAndDirection: SortAndDirection =
        SortAndDirection(
            ItemSortBy.DEFAULT,
            SortOrder.ASCENDING,
        ),
    val itemFilter: GetItemsFilter = GetItemsFilter(),
    val viewOptions: CollectionViewOptions = CollectionViewOptions(),
    val items: List<BaseItem?> = emptyList(),
    val separateItems: Map<BaseItemKind, HomeRowLoadingState> = emptyMap(),
    val logoImageUrl: String? = null,
    val quickList: StreamingQuickList? = null,
    /** The quick list being loaded, while the controls stay on screen. */
    val quickListLoading: StreamingQuickList? = null,
    /** A streaming service's lists, once known; null for one without any (no quick-list buttons). */
    val justWatch: StreamingCollections.JustWatchLists? = null,
) {
    val isStreaming: Boolean
        get() = BuildConfig.FLAVOR == "weaselfin" && collection?.data?.let(StreamingCollections::isStreamingCollection) == true
}

private const val QUICK_LIST_CHUNK = 100

/** Titles before and after the focused one that [CollectionViewModel.recheckStatus] asks about: a few rows each way */
private const val RECHECK_BEFORE = 24
private const val RECHECK_AFTER = 48

/** What a card shows of a title's status: watched, favourite, unwatched episodes and progress */
private fun UserItemDataDto?.cardStatus() =
    listOf(this?.played, this?.isFavorite, this?.unplayedItemCount, this?.playbackPositionTicks, this?.playedPercentage)

private fun BaseItem.withUserData(userData: UserItemDataDto) = copy(data = data.copy(userData = userData))

private fun List<BaseItem>.limited(quickList: StreamingQuickList) =
    if (quickList == StreamingQuickList.TOP_10 && size > 10) take(10) else this

/** Keep the full order for each type before taking the first ten. */
private class VerifiedList(
    val userId: UUID,
    private val items: List<BaseItem>,
    val total: Int,
    private val quickList: StreamingQuickList,
    val reusable: () -> Boolean,
) {
    private val all = items.limited(quickList)
    private val byType = items.groupBy { it.type }.mapValues { it.value.limited(quickList) }

    fun selected(types: List<BaseItemKind>?): List<BaseItem> =
        when {
            types.isNullOrEmpty() -> all
            types.size == 1 -> byType[types.first()].orEmpty()
            else -> items.filter { it.type in types }.limited(quickList)
        }
}

/** Titles the page can show at once, and the verified member total for the header */
private class LocalSelection(
    val items: List<BaseItem>,
    val total: Int,
)

/** Whether [new] shows the same titles as [old], in the same order with the same details (plain lists only) */
private fun sameTitles(
    old: List<BaseItem?>,
    new: List<BaseItem?>,
): Boolean {
    if (old === new) return true
    if (old is RequestPager<*> || new is RequestPager<*> || old.size != new.size) return false
    for (index in new.indices) {
        val a = old[index]
        val b = new[index]
        if (a !== b && a != b) return false
    }
    return true
}

private data class DataKey(
    val sort: SortAndDirection,
    val filter: GetItemsFilter,
    val separateTypes: Boolean,
    val quickList: StreamingQuickList?,
)

private val StreamingDefaultSort = SortAndDirection(ItemSortBy.PREMIERE_DATE, SortOrder.DESCENDING)

private val StreamingViewOptions =
    CollectionViewOptions(
        separateTypes = false,
        cardViewOptions = ViewOptions(showTitles = true),
    )
