package com.github.damontecres.wholphin.ui.detail.collection

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.filter.FilterValueOption
import com.github.damontecres.wholphin.data.filter.ItemFilterBy
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.GetItemsFilter
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.LibraryDisplayInfo
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.BackdropService
import com.github.damontecres.wholphin.services.FavoriteWatchManager
import com.github.damontecres.wholphin.services.FilterOptionCache
import com.github.damontecres.wholphin.services.HomeFreshness
import com.github.damontecres.wholphin.services.ImageUrlService
import com.github.damontecres.wholphin.services.JustWatchRowService
import com.github.damontecres.wholphin.services.KeyValueService
import com.github.damontecres.wholphin.services.LibraryDisplayInfoCache
import com.github.damontecres.wholphin.services.MediaManagementService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.services.SavedHome
import com.github.damontecres.wholphin.services.ServerReportService
import com.github.damontecres.wholphin.services.StreamingCollections
import com.github.damontecres.wholphin.services.StreamingQuickList
import com.github.damontecres.wholphin.services.StreamingQuickListService
import com.github.damontecres.wholphin.services.ThemeSongPlayer
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.services.deleteItem
import com.github.damontecres.wholphin.ui.DEFAULT_PAGE_SIZE
import com.github.damontecres.wholphin.ui.SlimItemFields
import com.github.damontecres.wholphin.ui.collectLatestIn
import com.github.damontecres.wholphin.ui.components.ViewOptionImageType
import com.github.damontecres.wholphin.ui.components.ViewOptions
import com.github.damontecres.wholphin.ui.components.isKidOrUnknown
import com.github.damontecres.wholphin.ui.data.RowColumn
import com.github.damontecres.wholphin.ui.data.SortAndDirection
import com.github.damontecres.wholphin.ui.formatTypeName
import com.github.damontecres.wholphin.ui.launchDefault
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.showToast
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
import kotlinx.coroutines.withTimeoutOrNull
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
import java.util.concurrent.atomic.AtomicLong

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
        private val libraryDisplayInfoCache: LibraryDisplayInfoCache,
        private val imageUrlService: ImageUrlService,
        val serverReportService: ServerReportService,
        private val filterOptionCache: FilterOptionCache,
        private val quickListService: StreamingQuickListService,
        private val justWatchRowService: JustWatchRowService,
        private val collectionDetailsMemory: CollectionDetailsMemory,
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

        private val sessionEpoch = serverRepository.sessionEpoch.value
        private var memberJob: Job? = null
        private var prebuildJob: Job? = null
        private var themeJob: Job? = null
        private var reopenJob: Job? = null
        private var statusJob: Job? = null
        private var membersJob: Job? = null
        private var openingHandle: AutoCloseable? = null

        @Volatile
        private var streamingConfirmed = CompletableDeferred<Boolean>()

        /** One complete adult ranking per button. Replacing this map also retires writers from an earlier visit. */
        @Volatile
        private var verifiedLists = ConcurrentHashMap<StreamingQuickList, VerifiedList>()

        // Main-thread lifecycle callbacks only. A page first created underneath a
        // different destination has already missed part of the visit.
        private var firstVisibleOpen = true
        private var lastSubmittedBackdropId: UUID? = null
        private var nonStreamingFreshnessMark: Long = HomeFreshness.mark()

        /** The cards have been set to show wide artwork: ask for it from then on. Only the default sends posters alone. */
        @Volatile
        private var wideImages = false

        @Volatile
        private var skipInitialDataKey: DataKey? = null

        /** The selection the titles on screen belong to, while another one can still be loading over them */
        @Volatile
        private var shownKey: DataKey? = null

        /** How many titles the server said a streaming service has, until its list or the server's own count is in */
        @Volatile
        private var serverCount: Int? = null

        @Volatile
        private var visitStatus = VisitStatus()

        private val _state = MutableStateFlow(CollectionState())
        val state: StateFlow<CollectionState> = _state

        init {
            addCloseable {
                openingHandle?.close()
                openingHandle = null
                release()
            }
            val trace = PerfTrace.token()
            val initialUser = serverRepository.currentUser
            val isAdult = initialUser != null && !isKidOrUnknown(initialUser)
            if (PerfFeatures.navigation) collectionDetailsMemory.retainEpoch(sessionEpoch)

            val clicked =
                (navigationManager.backStack.lastOrNull() as? Destination.MediaItem)
                    ?.takeIf { dest ->
                        dest.itemId == itemId &&
                            (dest.openingEpoch < 0L || dest.openingEpoch == sessionEpoch) &&
                            (dest.openingUserId == null || dest.openingUserId == initialUser?.id)
                    }?.openingCard
                    ?.takeIf { it.id == itemId && isAdult }
            val earlyService =
                clicked?.takeIf {
                    BuildConfig.FLAVOR == "weaselfin" && StreamingCollections.isStreamingCollection(it.data)
                }
            val earlyNonStreaming =
                clicked?.takeIf {
                    earlyService == null && it.type == BaseItemKind.BOX_SET && canUseAdultPreview(initialUser)
                }

            // A streaming collection's list is checked against the server's member count; asked for alongside the collection.
            // Known non-streaming collections skip this completely; unknown deep links skip header preflight.
            val opening =
                if (BuildConfig.FLAVOR == "weaselfin" && initialUser != null) {
                    when {
                        earlyService != null -> quickListService.opening(initialUser.id, itemId)
                        earlyNonStreaming != null -> null
                        else -> quickListService.openingWithoutHeader(initialUser.id, itemId)
                    }
                } else {
                    null
                }
            openingHandle = opening
            serverCount = earlyService?.data?.childCount

            val cachedPrefs = initialUser?.let { libraryDisplayInfoCache.getCached(it, itemId) }
            var rememberedNonStreaming: CollectionDetailsMemory.Snapshot? = null
            var rememberedNonStreamingKey: CollectionDetailsMemory.Key? = null
            val rememberedFreshnessMark = HomeFreshness.mark()
            var earlyMemberStarted = false

            // Synchronously seed preview state before returning from init() so Fragment renders controls on Frame 1
            // with zero throwaway LoadingPageView flash or IO hop.
            if (earlyService != null) {
                // The tile's aggregate count can include episodes outside the Movies/Shows list.
                val preview =
                    if (PerfFeatures.streaming) {
                        earlyService.copy(data = earlyService.data.copy(childCount = null, canDelete = false))
                    } else {
                        earlyService.copy(data = earlyService.data.copy(canDelete = false))
                    }
                val initialFilter = cachedPrefs?.filter ?: GetItemsFilter()
                val rawSort = cachedPrefs?.sortAndDirection ?: SortAndDirection(ItemSortBy.DEFAULT, SortOrder.ASCENDING)
                val initialSort = if (rawSort.sort == ItemSortBy.DEFAULT) StreamingDefaultSort else rawSort
                _state.value =
                    CollectionState(
                        collection = preview,
                        viewOptions = StreamingViewOptions,
                        quickList = StreamingQuickList.NEW,
                        itemFilter = initialFilter,
                        sortAndDirection = initialSort,
                        justWatch = StreamingCollections.justWatch(earlyService.name),
                        verified = false,
                    )
                if (cachedPrefs != null) {
                    earlyMemberStarted = true
                    memberJob = listenForStateUpdates()
                }
            } else if (earlyNonStreaming != null && initialUser != null) {
                val initialFilter = cachedPrefs?.filter ?: GetItemsFilter()
                val initialSort = cachedPrefs?.sortAndDirection ?: SortAndDirection(ItemSortBy.DEFAULT, SortOrder.ASCENDING)
                val initialViewOptions =
                    viewOptionsFlow.value.let {
                        it.copy(cardViewOptions = it.cardViewOptions.copy(showDetails = false))
                    }
                val memKey =
                    if (PerfFeatures.navigation && !initialViewOptions.separateTypes) {
                        nonStreamingMemoryKey(initialUser, initialSort, initialFilter, separateTypes = false)
                    } else {
                        null
                    }
                val snap = memKey?.let { collectionDetailsMemory.get(it, rememberedFreshnessMark) }
                if (snap != null && snap.window != null) {
                    rememberedNonStreaming = snap
                    rememberedNonStreamingKey = memKey
                    // Read by the pager's request
                    wideImages = snap.wideImages
                    val restoredPager = createNonStreamingPager(initialSort, initialFilter, typesInCollection, separateTypes = false)
                    restoredPager.restore(snap.window)
                    skipInitialDataKey = DataKey(initialSort, initialFilter, false, null, snap.wideImages)
                    _state.value =
                        CollectionState(
                            collection = snap.collection.copy(data = snap.collection.data.copy(canDelete = false)),
                            logoImageUrl = snap.logoImageUrl,
                            viewOptions = initialViewOptions,
                            itemFilter = initialFilter,
                            sortAndDirection = initialSort,
                            items = restoredPager,
                            loadingState = LoadingState.Success,
                            verified = false,
                            statusKnown = false,
                        )
                    earlyMemberStarted = true
                    memberJob = listenForStateUpdates()
                } else {
                    val logoUrl =
                        if (ImageType.LOGO in earlyNonStreaming.data.imageTags.orEmpty()) {
                            imageUrlService.getItemImageUrl(earlyNonStreaming, ImageType.LOGO)
                        } else {
                            null
                        }
                    _state.value =
                        CollectionState(
                            collection = earlyNonStreaming.copy(data = earlyNonStreaming.data.copy(canDelete = false)),
                            logoImageUrl = logoUrl,
                            viewOptions = initialViewOptions,
                            itemFilter = initialFilter,
                            sortAndDirection = initialSort,
                            loadingState = LoadingState.Loading,
                            verified = false,
                            statusKnown = false,
                        )
                    // Launch non-streaming members at t=0 in parallel with fast header verification!
                    earlyMemberStarted = true
                    memberJob = listenForStateUpdates()
                }
            }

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
                val confirmGate = streamingConfirmed
                try {
                    val user = serverRepository.currentUser
                    if (sessionEpoch != serverRepository.sessionEpoch.value) return@launchIO
                    val headerStartedNanos = collectionDetailsMemory.nanoTime()
                    val headerFreshnessMark = HomeFreshness.mark()
                    val openingHeader = (opening as? StreamingQuickListService.Opening)?.header
                    val earlyJustWatch =
                        if (earlyService != null && user != null) {
                            async {
                                runCatching { justWatchRowService.serviceLists(user.id, itemId, earlyService.name) }.getOrNull()
                            }
                        } else {
                            null
                        }
                    val details =
                        async {
                            PerfTrace.stage("collection_metadata_start", trace)
                            runCatching {
                                when {
                                    earlyService != null && user != null && PerfFeatures.streaming -> {
                                        if (openingHeader != null) {
                                            openingHeader.await() ?: resolveNonStreamingFallback(user.id)
                                        } else {
                                            PerfTrace.stage("streaming_header_start", trace)
                                            streamingHeader(user.id)
                                        }
                                    }

                                    earlyNonStreaming != null && user != null && PerfFeatures.navigation -> {
                                        fastNonStreamingHeader(user.id)
                                    }

                                    else -> {
                                        api.userLibraryApi
                                            .getItem(itemId = itemId, userId = user?.id)
                                            .content
                                            .let { BaseItem(it, false) }
                                    }
                                }
                            }
                        }
                    val preferences = cachedPrefs ?: user?.let { libraryDisplayInfoCache.getItem(it, itemId) }
                    if (sessionEpoch != serverRepository.sessionEpoch.value) return@launchIO
                    if (preferences != null) {
                        _state.update { current ->
                            val sort =
                                if (current.isStreaming && preferences.sortAndDirection.sort == ItemSortBy.DEFAULT) {
                                    StreamingDefaultSort
                                } else {
                                    preferences.sortAndDirection
                                }
                            current.copy(itemFilter = preferences.filter, sortAndDirection = sort)
                        }
                    }
                    // Only a just-selected adult service tile can start a list before the parent response.
                    // Deep links, restored pages and restricted profiles always resolve metadata first.
                    if (earlyService != null && !earlyMemberStarted) {
                        earlyMemberStarted = true
                        memberJob = listenForStateUpdates()
                    }
                    val collection = details.await().getOrThrow()
                    if (sessionEpoch != serverRepository.sessionEpoch.value) return@launchIO
                    val confirmed = BuildConfig.FLAVOR == "weaselfin" && StreamingCollections.isStreamingCollection(collection.data)
                    PerfTrace.stage("collection_metadata_ready", trace)
                    val sameService = earlyService != null && confirmed
                    val sameNonStreaming = earlyNonStreaming != null && !confirmed
                    val fastHeader = earlyNonStreaming != null && user != null && PerfFeatures.navigation
                    val keepMembers = sameService || sameNonStreaming
                    if (!keepMembers) memberJob?.cancel()
                    if (!confirmed) {
                        earlyJustWatch?.cancel()
                        opening?.close()
                        openingHandle = null
                    }
                    // Skip duplicate/unnecessary collection backdrop work on Neon streaming collections (wordmark shown instead).
                    if (!(confirmed && AppTheme.isNeon)) {
                        submitCollectionBackdrop(collection)
                    }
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
                        val resolvedCollection =
                            if (sameNonStreaming) {
                                val shown = it.collection?.data
                                collection.copy(
                                    data =
                                        collection.data.copy(
                                            childCount = collection.data.childCount ?: shown?.childCount,
                                            // Its watched or favourite state was changed here while the header loaded
                                            userData =
                                                if (it.statusKnown) {
                                                    shown?.userData ?: collection.data.userData
                                                } else {
                                                    collection.data.userData
                                                },
                                        ),
                                )
                            } else {
                                collection
                            }
                        it.copy(
                            collection = resolvedCollection,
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
                            justWatch = if (confirmed) it.justWatch else null,
                            items = if (keepMembers) it.items else emptyList(),
                            loadingState = if (keepMembers) it.loadingState else LoadingState.Loading,
                            verified = true,
                            statusKnown = streaming || !fastHeader || it.statusKnown,
                        )
                    }
                    // A collector released here can now update the verified header's member count.
                    confirmGate.complete(confirmed)
                    if (confirmed) {
                        serverRepository.currentUser?.id?.let { userId ->
                            viewModelScope.launchIO {
                                // The server says which lists this service has (owner, 2026-10-16)
                                val justWatch =
                                    earlyJustWatch?.await() ?: justWatchRowService.serviceLists(userId, collection.id, collection.name)
                                if (sessionEpoch == serverRepository.sessionEpoch.value) {
                                    _state.update { if (it.justWatch == justWatch) it else it.copy(justWatch = justWatch) }
                                    quickListService.prefetch(userId, justWatch)
                                    val visit = verifiedLists
                                    if (visit.containsKey(StreamingQuickList.NEW)) {
                                        schedulePrebuildRankings(userId, visit)
                                    }
                                }
                            }
                        }
                    } else {
                        if (rememberedNonStreaming != null && sameNonStreaming && rememberedNonStreamingKey != null) {
                            if (HomeFreshness.mark() != rememberedFreshnessMark) {
                                skipInitialDataKey = null
                                memberJob?.cancel()
                                memberJob = listenForStateUpdates()
                            } else {
                                val resolved = state.value.collection ?: collection
                                collectionDetailsMemory.put(
                                    rememberedNonStreamingKey,
                                    rememberedNonStreaming.copy(
                                        collection = resolved,
                                        logoImageUrl = logoImageUrl,
                                        stamp = CollectionDetailsMemory.Stamp(headerFreshnessMark, headerStartedNanos),
                                    ),
                                )
                                recheckMembers()
                            }
                        } else if (sameNonStreaming) {
                            saveNonStreamingMemory(headerFreshnessMark, headerStartedNanos)
                        }
                        if (fastHeader) loadCollectionStatus()
                        // Defer theme song lookup on non-streaming collections so it never competes with first-poster loads.
                        scheduleNonStreamingThemeSong()
                    }
                    if (!keepMembers) memberJob = listenForStateUpdates()
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    memberJob?.cancel()
                    confirmGate.complete(false)
                    opening?.close()
                    openingHandle = null
                    collectionDetailsMemory.forgetItem(itemId)
                    if (sessionEpoch != serverRepository.sessionEpoch.value) return@launchIO
                    Timber.e(ex, "Error getting collection %s", itemId)
                    _state.update {
                        it.copy(
                            collection = null,
                            items = emptyList(),
                            separateItems = emptyMap(),
                            loadingState = LoadingState.Error(ex),
                            verified = false,
                        )
                    }
                } finally {
                    // Every early return (including a switch during the header read) releases waiters.
                    if (!confirmGate.isCompleted) {
                        memberJob?.cancel()
                        confirmGate.complete(false)
                        opening?.close()
                        openingHandle = null
                    }
                    if (sessionEpoch != serverRepository.sessionEpoch.value) _state.value = CollectionState()
                }
            }
        }

        private fun canUseAdultPreview(user: JellyfinUser?): Boolean {
            if (user == null || isKidOrUnknown(user)) return false
            if (user.rowId <= 0 || user.policyState != PolicyState.ADULT || user.maxParentalRating != null ||
                user.accessToken.isNullOrBlank() || sessionEpoch != serverRepository.sessionEpoch.value
            ) {
                return false
            }
            val dto = serverRepository.currentUserDto
            if (dto != null && (dto.id != user.id || !SavedHome.permitsSnapshot(dto.policy))) return false
            return true
        }

        private fun nonStreamingMemoryKey(
            user: JellyfinUser?,
            sort: SortAndDirection,
            filter: GetItemsFilter,
            separateTypes: Boolean,
        ): CollectionDetailsMemory.Key? {
            if (!PerfFeatures.navigation || user == null || !canUseAdultPreview(user)) return null
            val dto = serverRepository.currentUserDto?.takeIf { it.id == user.id } ?: return null
            val policy = dto.policy?.takeIf { SavedHome.permitsSnapshot(it) } ?: return null
            return CollectionDetailsMemory.Key.of(
                user = user,
                epoch = sessionEpoch,
                itemId = itemId,
                policy = policy,
                sortAndDirection = sort,
                itemFilter = filter,
                separateTypes = separateTypes,
            )
        }

        private fun saveNonStreamingMemory(
            freshnessMark: Long,
            startedNanos: Long,
        ) {
            val current = state.value
            if (current.isStreaming || !current.verified || current.viewOptions.separateTypes) return
            val collection = current.collection ?: return
            val pager = current.items as? ApiRequestPager<*> ?: return
            val window = pager.window(0) ?: return
            val key =
                nonStreamingMemoryKey(
                    serverRepository.currentUser,
                    current.sortAndDirection,
                    current.itemFilter,
                    separateTypes = false,
                ) ?: return
            collectionDetailsMemory.put(
                key,
                CollectionDetailsMemory.Snapshot(
                    collection = collection,
                    logoImageUrl = current.logoImageUrl,
                    window = window,
                    stamp = CollectionDetailsMemory.Stamp(freshnessMark, startedNanos),
                    wideImages =
                        (pager.request as? GetItemsRequest)?.enableImageTypes?.contains(ViewOptionImageType.THUMB.imageType) == true,
                ),
            )
        }

        private fun scheduleNonStreamingThemeSong() {
            themeJob?.cancel()
            themeJob =
                viewModelScope.launchIO {
                    delay(THEME_SONG_DEFER_MS)
                    if (sessionEpoch == serverRepository.sessionEpoch.value && !state.value.isStreaming) {
                        themeSongPlayer.playThemeFor(itemId, owner = this@CollectionViewModel)
                    }
                }
        }

        private fun submitCollectionBackdrop(collection: BaseItem) {
            if (lastSubmittedBackdropId == collection.id) return
            lastSubmittedBackdropId = collection.id
            viewModelScope.launchIO { backdropService.submit(collection, pauseFirst = false) }
        }

        /**
         * Fast header lookup for non-streaming BoxSets: avoids recursive `ChildCount` + `UserData`
         * scan on `GET /Items/{id}` by running a lightweight `ids` query in parallel with an
         * `isFavorite=true` probe (falling back to `getItem` only if empty or non-BoxSet).
         * [loadCollectionStatus] asks for the watched state afterwards.
         */
        private suspend fun fastNonStreamingHeader(userId: UUID): BaseItem {
            val headerRequest =
                GetItemsRequest(
                    userId = userId,
                    ids = listOf(itemId),
                    fields = NonStreamingHeaderFields,
                    enableUserData = false,
                    enableTotalRecordCount = false,
                )
            val favRequest =
                GetItemsRequest(
                    userId = userId,
                    ids = listOf(itemId),
                    isFavorite = true,
                    limit = 1,
                    enableImages = false,
                    enableUserData = false,
                    enableTotalRecordCount = false,
                )
            return coroutineScope {
                val headerDeferred = async { GetItemsRequestHandler.execute(api, headerRequest).content.items }
                val favDeferred =
                    async {
                        try {
                            GetItemsRequestHandler
                                .execute(api, favRequest)
                                .content.items
                                .any { it.id == itemId }
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            // Unknown, which isn't the same as not a favourite
                            Timber.w(ex, "Couldn't tell whether collection %s is a favourite", itemId)
                            null
                        }
                    }
                val found = headerDeferred.await().singleOrNull { it.id == itemId && it.type == BaseItemKind.BOX_SET }
                if (found == null) {
                    favDeferred.cancel()
                    currentCoroutineContext().ensureActive()
                    if (sessionEpoch != serverRepository.sessionEpoch.value || serverRepository.currentUser?.id != userId) {
                        throw CancellationException()
                    }
                    val full = api.userLibraryApi.getItem(itemId = itemId, userId = userId).content
                    if (full.id != itemId) throw InvalidStatusException(404)
                    return@coroutineScope BaseItem(full, false)
                }
                val isFavorite = favDeferred.await()
                val userData =
                    found.userData ?: state.value.collection
                        ?.data
                        ?.userData
                val resolved =
                    found.copy(
                        userData =
                            if (isFavorite == null) {
                                userData
                            } else {
                                userData?.copy(isFavorite = isFavorite)
                                    ?: UserItemDataDto(
                                        playbackPositionTicks = 0L,
                                        playCount = 0,
                                        isFavorite = isFavorite,
                                        played = false,
                                        key = found.id.toString(),
                                        itemId = found.id,
                                    )
                            },
                    )
                BaseItem(resolved, false)
            }
        }

        /** The collection's own watched and favourite state, which the server counts from its members: never waited for */
        private fun loadCollectionStatus(): Job {
            statusJob?.takeIf { it.isActive }?.let { return it }
            val userId = serverRepository.currentUser?.id
            return viewModelScope
                .launchIO {
                    try {
                        if (userId == null || sessionEpoch != serverRepository.sessionEpoch.value) return@launchIO
                        val request =
                            GetItemsRequest(
                                userId = userId,
                                ids = listOf(itemId),
                                enableUserData = true,
                                enableImages = false,
                                enableTotalRecordCount = false,
                            )
                        val userData =
                            GetItemsRequestHandler
                                .execute(api, request)
                                .content.items
                                .firstOrNull { it.id == itemId }
                                ?.userData ?: return@launchIO
                        currentCoroutineContext().ensureActive()
                        if (sessionEpoch != serverRepository.sessionEpoch.value || serverRepository.currentUser?.id != userId) {
                            return@launchIO
                        }
                        _state.update { s ->
                            val shown = s.collection?.takeIf { !s.isStreaming } ?: return@update s
                            s.copy(collection = shown.withUserData(userData), statusKnown = true)
                        }
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.w(ex, "Couldn't load the state of collection %s", itemId)
                    }
                }.also { statusJob = it }
        }

        /** Before the menu opens: give the collection's watched and favourite state a moment to arrive */
        suspend fun awaitCollectionStatus() {
            if (state.value.statusKnown) return
            withTimeoutOrNull(STATUS_WAIT_MS) { loadCollectionStatus().join() }
        }

        /**
         * The page came back with the titles it had: ask quietly for changes made on another device, which
         * [HomeFreshness] can't know about, and change the cards in place only when something differs.
         */
        private fun recheckMembers() {
            membersJob?.cancel()
            val before = state.value
            val freshness = HomeFreshness.mark()
            val started = collectionDetailsMemory.nanoTime()

            fun current(s: CollectionState) =
                sessionEpoch == serverRepository.sessionEpoch.value && s.verified && !s.isStreaming &&
                    s.itemFilter == before.itemFilter && s.sortAndDirection == before.sortAndDirection &&
                    s.viewOptions.separateTypes == before.viewOptions.separateTypes

            membersJob =
                viewModelScope.launchIO {
                    try {
                        if (before.viewOptions.separateTypes) {
                            before.separateItems.forEach { (type, row) ->
                                if (row !is HomeRowLoadingState.Success) return@forEach
                                val shown = row.items as? ApiRequestPager<*> ?: return@forEach
                                val fresh = fetchItems(before.sortAndDirection, before.itemFilter, listOf(type))
                                if (fresh.size == shown.size && fresh.loadedPageAt(0) == shown.loadedPageAt(0)) return@forEach
                                _state.update {
                                    if (current(it) && it.separateItems[type] === row) {
                                        it.copy(separateItems = it.separateItems + (type to row.copy(items = fresh)))
                                    } else {
                                        it
                                    }
                                }
                            }
                            return@launchIO
                        }
                        val pager = before.items as? ApiRequestPager<*> ?: return@launchIO
                        if (!pager.refreshLoaded()) return@launchIO
                        _state.update {
                            val shown = it.collection
                            if (current(it) && it.items === pager && shown != null && it.itemFilter == GetItemsFilter()) {
                                it.copy(collection = shown.copy(data = shown.data.copy(childCount = pager.size)))
                            } else {
                                it
                            }
                        }
                        val now = state.value
                        if (current(now) && now.items === pager) saveNonStreamingMemory(freshness, started)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.w(ex, "Couldn't check collection %s for changes", itemId)
                    }
                }
        }

        private suspend fun resolveNonStreamingFallback(userId: UUID): BaseItem {
            currentCoroutineContext().ensureActive()
            if (sessionEpoch != serverRepository.sessionEpoch.value || serverRepository.currentUser?.id != userId) {
                throw CancellationException()
            }
            val full = api.userLibraryApi.getItem(itemId = itemId, userId = userId).content
            if (full.id != itemId || StreamingCollections.isStreamingCollection(full)) throw InvalidStatusException(404)
            return BaseItem(full, false)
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
                    fields = StreamingQuickListService.StreamingHeaderFields,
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
            return resolveNonStreamingFallback(userId)
        }

        fun release() {
            themeJob?.cancel()
            themeJob = null
            themeSongPlayer.stop(owner = this)
        }

        internal fun onKeptOnPop() {
            recheckJob?.cancel()
            membersJob?.cancel()
            prebuildJob?.cancel()
            themeJob?.cancel()
            themeJob = null
            themeSongPlayer.stop(owner = this)
        }

        internal fun canReuseOnPop(): Boolean {
            if (!PerfFeatures.navigation) return false
            val s = state.value
            if (!s.verified || s.loadingState != LoadingState.Success || s.collection == null) return false
            if (s.isStreaming) {
                if (!PerfFeatures.streaming) return false
                if (!streamingConfirmed.isCompleted || !streamingConfirmed.getCompleted()) return false
            } else {
                if (HomeFreshness.mark() != nonStreamingFreshnessMark) return false
            }
            val user = serverRepository.currentUser ?: return false
            val dto = serverRepository.currentUserDto ?: return false
            val policy = dto.policy ?: return false
            return sessionEpoch == serverRepository.sessionEpoch.value &&
                !isKidOrUnknown(user) &&
                user.rowId > 0 &&
                user.policyState == PolicyState.ADULT &&
                user.maxParentalRating == null &&
                !user.accessToken.isNullOrBlank() &&
                dto.id == user.id &&
                SavedHome.permitsSnapshot(policy)
        }

        /**
         * Re-validate a pop-retained adult collection when reopened.
         * Streaming collections keep controls visible immediately while enforcing full header + membership
         * validation. Non-streaming BoxSets reuse their already-bound verified grid synchronously when unchanged.
         */
        internal fun onReopened(destination: Destination.MediaItem): Boolean {
            if (!canReuseOnPop()) return false
            val user = serverRepository.currentUser ?: return false
            if (destination.itemId != itemId) return false
            if (destination.openingEpoch >= 0L && destination.openingEpoch != sessionEpoch) return false
            if (destination.openingUserId != null && destination.openingUserId != user.id) return false

            if (!state.value.isStreaming) {
                firstVisibleOpen = true
                focusedPosition = 0
                lastSubmittedBackdropId = null
                recheckMembers()
                loadCollectionStatus()
                return true
            }

            val trace = PerfTrace.token()
            reopenJob?.cancel()
            memberJob?.cancel()
            recheckJob?.cancel()
            prebuildJob?.cancel()
            openingHandle?.close()
            openingHandle = null

            // FragmentTransaction.show() triggers onPageActive() right after preparePopReopen(); treat as first open.
            firstVisibleOpen = true
            focusedPosition = 0
            lastSubmittedBackdropId = null
            verifiedLists = ConcurrentHashMap()
            visitStatus = VisitStatus()
            val confirmGate = CompletableDeferred<Boolean>()
            streamingConfirmed = confirmGate

            val opening = quickListService.opening(user.id, itemId)
            openingHandle = opening
            shownKey = null
            val known =
                destination.openingCard?.data?.childCount ?: state.value.collection
                    ?.data
                    ?.childCount
            if (known != null) serverCount = known

            val cachedPrefs = libraryDisplayInfoCache.getCached(user, itemId)
            val initialFilter = cachedPrefs?.filter ?: GetItemsFilter()
            val rawSort = cachedPrefs?.sortAndDirection ?: SortAndDirection(ItemSortBy.DEFAULT, SortOrder.ASCENDING)
            val initialSort = if (rawSort.sort == ItemSortBy.DEFAULT) StreamingDefaultSort else rawSort

            _state.update { current ->
                val header = current.collection?.let { c -> c.copy(data = c.data.copy(childCount = null, canDelete = false)) }
                current.copy(
                    collection = header,
                    loadingState = LoadingState.Loading,
                    items = emptyList(),
                    separateItems = emptyMap(),
                    quickList = StreamingQuickList.NEW,
                    quickListLoading = null,
                    itemFilter = initialFilter,
                    sortAndDirection = initialSort,
                    verified = false,
                )
            }

            memberJob = listenForStateUpdates()

            val openingHeader = (opening as? StreamingQuickListService.Opening)?.header
            reopenJob =
                viewModelScope.launchIO {
                    try {
                        val justWatchDeferred =
                            async {
                                runCatching { justWatchRowService.serviceLists(user.id, itemId, state.value.collection?.name) }.getOrNull()
                            }
                        PerfTrace.stage("collection_metadata_start", trace)
                        val collection =
                            if (openingHeader != null) {
                                openingHeader.await() ?: resolveNonStreamingFallback(user.id)
                            } else {
                                PerfTrace.stage("streaming_header_start", trace)
                                streamingHeader(user.id)
                            }
                        if (sessionEpoch != serverRepository.sessionEpoch.value) return@launchIO
                        val confirmed = BuildConfig.FLAVOR == "weaselfin" && StreamingCollections.isStreamingCollection(collection.data)
                        PerfTrace.stage("collection_metadata_ready", trace)
                        if (!confirmed) {
                            justWatchDeferred.cancel()
                            memberJob?.cancel()
                            opening.close()
                            openingHandle = null
                        }
                        if (!(confirmed && AppTheme.isNeon)) {
                            submitCollectionBackdrop(collection)
                        }
                        val logoImageUrl =
                            if (ImageType.LOGO in collection.data.imageTags.orEmpty()) {
                                imageUrlService.getItemImageUrl(collection, ImageType.LOGO)
                            } else {
                                null
                            }
                        _state.update {
                            it.copy(
                                collection = collection,
                                logoImageUrl = logoImageUrl,
                                viewOptions =
                                    if (confirmed) {
                                        StreamingViewOptions
                                    } else {
                                        viewOptionsFlow.value.let { vo ->
                                            vo.copy(cardViewOptions = vo.cardViewOptions.copy(showDetails = false))
                                        }
                                    },
                                quickList = if (confirmed) it.quickList else null,
                                quickListLoading = if (confirmed) it.quickListLoading else null,
                                justWatch = if (confirmed) it.justWatch else null,
                                items = if (confirmed) it.items else emptyList(),
                                loadingState = if (confirmed) it.loadingState else LoadingState.Loading,
                                verified = true,
                            )
                        }
                        confirmGate.complete(confirmed)
                        if (confirmed) {
                            val jw = justWatchDeferred.await()
                            if (sessionEpoch == serverRepository.sessionEpoch.value) {
                                _state.update { if (it.justWatch == jw) it else it.copy(justWatch = jw) }
                                quickListService.prefetch(user.id, jw)
                                val visit = verifiedLists
                                if (visit.containsKey(StreamingQuickList.NEW)) {
                                    schedulePrebuildRankings(user.id, visit)
                                }
                            }
                        } else {
                            memberJob = listenForStateUpdates()
                            scheduleNonStreamingThemeSong()
                        }
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        memberJob?.cancel()
                        confirmGate.complete(false)
                        opening.close()
                        openingHandle = null
                        if (sessionEpoch != serverRepository.sessionEpoch.value) return@launchIO
                        Timber.e(ex, "Error re-verifying reopened collection %s", itemId)
                        _state.update {
                            it.copy(
                                collection = null,
                                items = emptyList(),
                                separateItems = emptyMap(),
                                loadingState = LoadingState.Error(ex),
                                verified = false,
                            )
                        }
                    } finally {
                        if (!confirmGate.isCompleted) {
                            memberJob?.cancel()
                            confirmGate.complete(false)
                            opening.close()
                            openingHandle = null
                        }
                        if (sessionEpoch != serverRepository.sessionEpoch.value) _state.value = CollectionState()
                    }
                }
            return true
        }

        /**
         * Collects on [state] and fetches data when needed
         */
        private fun listenForStateUpdates() =
            viewModelScope.launchDefault {
                var firstLoad = true
                state
                    .map {
                        if (!it.isStreaming && it.viewOptions.cardViewOptions.imageType != ViewOptionImageType.PRIMARY) {
                            wideImages = true
                        }
                        it.dataKey()
                    }.distinctUntilChanged()
                    .collectLatest { key ->
                        val (sort, filter, separateTypes, quickList) = key
                        val isFirstLoad = firstLoad
                        firstLoad = false
                        if (skipInitialDataKey == key) {
                            skipInitialDataKey = null
                            return@collectLatest
                        }
                        skipInitialDataKey = null
                        recheckJob?.cancel()
                        membersJob?.cancel()
                        try {
                            updateData(sort, filter, separateTypes, quickList, skipDebounce = isFirstLoad)
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            // A denial, stale session or failed load: no type button may show the kept list after it
                            prebuildJob?.cancel()
                            verifiedLists = ConcurrentHashMap()
                            shownKey = null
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

        private fun CollectionState.dataKey() = DataKey(sortAndDirection, itemFilter, viewOptions.separateTypes, quickList, wideImages)

        /** Load the titles again after an error */
        fun retry() {
            val failed = state.value
            if (failed.loadingState !is LoadingState.Error || !failed.canRetry) return
            memberJob?.cancel()
            skipInitialDataKey = null
            _state.update { it.copy(loadingState = LoadingState.Loading) }
            memberJob = listenForStateUpdates()
        }

        /**
         * [quickList] couldn't be loaded: say so, and go back to the selection whose titles are still on screen, without
         * asking the server again. Only a page without any loads the normal list.
         */
        private suspend fun keepShownTitles(
            failed: DataKey,
            quickList: StreamingQuickList,
            current: (CollectionState) -> Boolean,
        ) {
            showToast(context, context.getString(R.string.quick_list_error, context.getString(quickList.title)))
            val shown = shownKey
            var back = false
            _state.update {
                back = false
                when {
                    !current(it) -> {
                        it
                    }

                    shown == null -> {
                        it.copy(quickList = null, quickListLoading = null)
                    }

                    else -> {
                        back = shown != failed
                        it.copy(
                            sortAndDirection = shown.sort,
                            itemFilter = shown.filter,
                            quickList = shown.quickList,
                            quickListLoading = null,
                            loadingState = LoadingState.Success,
                        )
                    }
                }
            }
            if (!back || shown == null) return
            // The next pass waits for this one to end, so it always finds this. A list shown before its check answered
            // gets its pass: it joins that check, which may still replace or refuse the titles.
            val unchecked =
                shown.quickList == StreamingQuickList.NEW && PerfFeatures.streaming && !shown.separateTypes &&
                    quickListService.canFilterLocally(shown.filter) &&
                    !isKidOrUnknown(serverRepository.currentUser) && StreamingQuickList.NEW !in verifiedLists.keys
            if (!unchecked) skipInitialDataKey = shown
            if (shown.filter != failed.filter || shown.sort != failed.sort) rememberSelection()
        }

        private suspend fun updateData(
            sort: SortAndDirection,
            filter: GetItemsFilter,
            separateTypes: Boolean,
            quickList: StreamingQuickList?,
            skipDebounce: Boolean = false,
        ) {
            val job = currentCoroutineContext()[Job]
            val userId = serverRepository.currentUser?.id

            fun current(value: CollectionState) =
                job?.isActive != false && serverRepository.currentUser?.id == userId &&
                    sessionEpoch == serverRepository.sessionEpoch.value && value.itemFilter == filter &&
                    value.quickList == quickList && value.sortAndDirection == sort && value.viewOptions.separateTypes == separateTypes

            Timber.d("Begin updateData for %s", itemId)
            val key = DataKey(sort, filter, separateTypes, quickList, wideImages)
            // NEW with filters beyond the type buttons uses the server's sorted list instead
            val local = quickListService.canFilterLocally(filter)
            val useQuickList = quickList != null && state.value.isStreaming && (quickList != StreamingQuickList.NEW || local)
            if (!local && !skipDebounce) delay(110)
            if (!current(state.value)) return
            val visit = verifiedLists
            val whole = PerfFeatures.streaming && local && !separateTypes && !isKidOrUnknown(serverRepository.currentUser)
            val selected = state.value
            if (useQuickList && whole && selected.loadingState == LoadingState.Success) {
                val ready = localSelection(selected, filter, quickList)
                if (ready != null && sameTitles(selected.items, ready.items)) {
                    // The button already published this exact selection. Only newly visible statuses need work.
                    _state.update { if (current(it) && it.quickListLoading != null) it.copy(quickListLoading = null) else it }
                    if (current(state.value)) {
                        shownKey = key
                        recheckStatus(deferMs = RECHECK_DEFER_MS)
                    }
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
                try {
                    quickListService.newest(userId, itemId, serviceTypes).collect { progress ->
                        if (progress.items.isEmpty() && !progress.complete) return@collect
                        // A clicked tile can overlap work with access verification, never bypass it.
                        if (!streamingConfirmed.await() || !current(state.value)) return@collect
                        val list = if (whole) verified(visit, quickList, progress, userId) else null
                        val items =
                            when {
                                list != null -> list.selected(types, visitStatus)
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
                        if (current(state.value) && (items.isNotEmpty() || progress.complete)) shownKey = key
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    val status = StreamingQuickListService.httpStatus(ex)
                    // A refusal, or a list gone after it was shown from the saved copy, ends the page. A server that asked
                    // for fewer requests doesn't get the next one at once.
                    if (StreamingQuickListService.isRefusal(ex) || status == 429 || (shown && status == 404) ||
                        sessionEpoch != serverRepository.sessionEpoch.value
                    ) {
                        throw ex
                    }
                    // The whole list is one large request. The server's sorted list below comes in small pages.
                    Timber.w(ex, "Couldn't load the newest titles of collection %s", itemId)
                }
                if (!streamingConfirmed.await() || !current(state.value)) return
                _state.update { if (current(it)) it.copy(quickListLoading = null) else it }
                // A validated empty result is final. A second pass could disagree with this list.
                if (shown) {
                    recheckStatus(deferMs = RECHECK_DEFER_MS)
                    if (whole) schedulePrebuildRankings(userId, visit)
                    return
                }
            } else if (useQuickList) {
                // An instant selection already returned above. Signal a genuine reload beside the button.
                _state.update { if (current(it)) it.copy(quickListLoading = quickList) else it }
                if (!streamingConfirmed.await() || !current(state.value)) return
                val result =
                    try {
                        fetchQuickList(quickList, if (whole) GetItemsFilter() else filter, key)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        prebuildJob?.cancel()
                        // A refusal ends the page. A server that asked for fewer requests gets no other one either.
                        if (StreamingQuickListService.isRefusal(ex) || sessionEpoch != serverRepository.sessionEpoch.value ||
                            (shownKey == null && StreamingQuickListService.httpStatus(ex) == 429)
                        ) {
                            throw ex
                        }
                        if (!current(state.value)) return
                        Timber.e(ex, "Error fetching %s for collection %s", quickList, itemId)
                        keepShownTitles(key, quickList, ::current)
                        return
                    }
                if (!current(state.value)) return
                val types = filter.includeItemTypes
                val list = if (whole && userId != null) verified(visit, quickList, result, userId) else null
                val items =
                    when {
                        list != null -> list.selected(types, visitStatus)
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
                if (current(state.value)) {
                    shownKey = key
                    recheckStatus(deferMs = RECHECK_DEFER_MS)
                }
                return
            }
            if (!current(state.value) || (state.value.isStreaming && !streamingConfirmed.await())) return
            shownKey = null
            val fetchFreshness = HomeFreshness.mark()
            val fetchStarted = collectionDetailsMemory.nanoTime()
            _state.update {
                if (!current(it)) return@update it
                it.copy(
                    // These pages can't count the service's titles: show the count that came with its tile
                    collection =
                        if (it.isStreaming &&
                            it.collection?.data?.childCount == null
                        ) {
                            it.countedHeader(serverCount)
                        } else {
                            it.collection
                        },
                    loadingState = LoadingState.Loading,
                    items = emptyList(),
                    separateItems = emptyMap(),
                    quickListLoading = null,
                )
            }
            if (!separateTypes) {
                val types = if (state.value.isStreaming) StreamingCollections.types else typesInCollection
                val result = fetchItems(sort, filter, types)
                _state.update {
                    if (current(it)) {
                        val header =
                            if (!it.isStreaming && filter == GetItemsFilter() && !isKidOrUnknown(serverRepository.currentUser)) {
                                it.collection?.let { c ->
                                    if (c.data.childCount == result.size) c else c.copy(data = c.data.copy(childCount = result.size))
                                }
                            } else {
                                it.collection
                            }
                        it.copy(collection = header, items = result, loadingState = LoadingState.Success)
                    } else {
                        it
                    }
                }
                if (!state.value.isStreaming && state.value.verified) {
                    nonStreamingFreshnessMark = fetchFreshness
                    saveNonStreamingMemory(fetchFreshness, fetchStarted)
                }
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
            if (current(state.value)) shownKey = key
            Timber.d("End updateData for %s", itemId)
            if (state.value.isStreaming && !isKidOrUnknown(serverRepository.currentUser)) {
                val total = (openingHandle as? StreamingQuickListService.Opening)?.memberTotal() ?: return
                _state.update { if (current(it)) it.copy(collection = it.countedHeader(total)) else it }
            }
        }

        private fun schedulePrebuildRankings(
            userId: UUID,
            visit: ConcurrentHashMap<StreamingQuickList, VerifiedList>,
        ) {
            if (!PerfFeatures.streaming || isKidOrUnknown(serverRepository.currentUser)) return
            val justWatch = state.value.justWatch ?: return
            if (PREBUILD_QUICK_LISTS.all { visit.containsKey(it) }) return
            if (prebuildJob?.isActive == true) return
            prebuildJob =
                viewModelScope.launchDefault {
                    try {
                        val built = quickListService.prebuildRankings(userId, itemId, justWatch)
                        if (built.isEmpty() || visit !== verifiedLists || sessionEpoch != serverRepository.sessionEpoch.value) {
                            return@launchDefault
                        }
                        for ((quickList, progress) in built) {
                            if (!visit.containsKey(quickList)) {
                                verified(visit, quickList, progress, userId)
                            }
                        }
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.d(ex, "Skipped prebuilding quick lists for %s", itemId)
                    }
                }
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
            return VerifiedList(userId, progress.items, total, quickList, reusable, progress.byType).also { visit[quickList] = it }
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
            return LocalSelection(list.selected(filter.includeItemTypes, visitStatus), list.total)
        }

        private fun CollectionState.showing(selection: LocalSelection): CollectionState =
            copy(
                collection = countedHeader(selection.total),
                items = selection.items,
                loadingState = LoadingState.Success,
                quickListLoading = null,
            )

        /** The collection's members in [quickList] order, honoring [filter]. */
        private suspend fun fetchQuickList(
            quickList: StreamingQuickList,
            filter: GetItemsFilter,
            key: DataKey,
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
                    if (state.value.items === prefix) shownKey = key
                }
            }
            return ranked.copy(items = items, reusable = null)
        }

        private fun createNonStreamingPager(
            sort: SortAndDirection?,
            filter: GetItemsFilter?,
            types: List<BaseItemKind>,
            separateTypes: Boolean,
        ): ApiRequestPager<GetItemsRequest> {
            val request = createGetItemsRequest(sort, filter, types, streamingOverride = false)
            return ApiRequestPager(
                api,
                request,
                GetItemsRequestHandler,
                viewModelScope,
                pageSize = NON_STREAMING_PAGE_SIZE,
                useSeriesForPrimary = !separateTypes,
            )
        }

        private suspend fun fetchItems(
            sort: SortAndDirection?,
            filter: GetItemsFilter?,
            types: List<BaseItemKind>,
        ): ApiRequestPager<GetItemsRequest> {
            val request = createGetItemsRequest(sort, filter, types)
            val useSeriesForPrimary = !state.value.viewOptions.separateTypes
            val pageSize = if (!state.value.isStreaming) NON_STREAMING_PAGE_SIZE else DEFAULT_PAGE_SIZE
            return ApiRequestPager(
                api,
                request,
                GetItemsRequestHandler,
                viewModelScope,
                pageSize = pageSize,
                useSeriesForPrimary = useSeriesForPrimary,
            ).init()
        }

        private fun createGetItemsRequest(
            sort: SortAndDirection?,
            filter: GetItemsFilter?,
            types: List<BaseItemKind>,
            streamingOverride: Boolean? = null,
        ): GetItemsRequest {
            val streaming = streamingOverride ?: state.value.isStreaming
            val showDetails = state.value.viewOptions.cardViewOptions.showDetails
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
            val trimNonStreaming = !streaming && !showDetails
            val request =
                GetItemsRequest(
                    userId = serverRepository.currentUser?.id,
                    parentId = itemId,
                    includeItemTypes = includeItemTypes,
                    excludeItemTypes = excludeItemTypes,
                    recursive = false,
                    sortBy = sort?.let { listOf(sort.sort) },
                    sortOrder = sort?.let { listOf(sort.direction) },
                    fields = if (trimNonStreaming) NonStreamingGridFields else SlimItemFields,
                    enableImageTypes =
                        when {
                            !trimNonStreaming -> null

                            // A wide card falls back to the title's backdrop
                            wideImages -> listOf(ImageType.PRIMARY, ImageType.THUMB, ImageType.BACKDROP)

                            else -> listOf(ImageType.PRIMARY)
                        },
                    imageTypeLimit = if (trimNonStreaming) 1 else null,
                ).let {
                    val filtered = filter?.applyTo(it, false) ?: it
                    if (streaming) {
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
            val before = state.value
            val nextChoice = if (quickList == before.quickList) StreamingQuickList.NEW else quickList
            if (nextChoice == before.quickList) return
            if (before.isStreaming && !PerfFeatures.benchmark) PerfTrace.begin("streaming_filter")
            val trace = PerfTrace.token()?.takeIf { before.isStreaming }
            var selectedLocally = false
            // Pressing the selected list again goes back to NEW, the default
            _state.update {
                val choice = if (quickList == it.quickList) StreamingQuickList.NEW else quickList
                if (choice == it.quickList) return@update it
                // Previously verified lists need no loading pass.
                val ready = localSelection(it, it.itemFilter, choice)
                selectedLocally = ready != null
                if (ready != null) {
                    it.showing(ready).copy(quickList = choice)
                } else {
                    val keepGrid = PerfFeatures.streaming && choice != null && it.loadingState == LoadingState.Success && it.isStreaming
                    it.copy(
                        quickList = choice,
                        quickListLoading = if (keepGrid) choice else it.quickListLoading,
                        loadingState = if (keepGrid) it.loadingState else LoadingState.Loading,
                    )
                }
            }
            if (selectedLocally) shownKey = state.value.dataKey()
            if (trace != null) PerfTrace.stage(if (selectedLocally) "streaming_local_pick" else "streaming_service_pick", trace)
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
            if (selectedLocally) shownKey = state.value.dataKey()
            if (trace != null) PerfTrace.stage(if (selectedLocally) "streaming_local_pick" else "streaming_service_pick", trace)
            rememberSelection()
        }

        private fun rememberSelection() {
            val user = serverRepository.currentUser ?: return
            val current = state.value
            libraryDisplayInfoCache.saveItemDebounced(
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
            val userId = serverRepository.currentUser?.id
            val stamped =
                when (destination) {
                    is Destination.MediaItem -> destination.stampOpening(sessionEpoch, userId)
                    is Destination.SeriesOverview -> destination.stampOpening(sessionEpoch, userId)
                    else -> destination
                }
            navigationManager.navigateTo(stamped)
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
            prebuildJob?.cancel()
            if (verifiedLists.isNotEmpty() || state.value.loadingState == LoadingState.Success) {
                verifiedLists = ConcurrentHashMap()
                PerfTrace.stage("streaming_lists_retired")
            }
            recheckJob?.cancel()
            visitStatus = VisitStatus()
            recheckStatus(deferMs = 0L)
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
        fun recheckStatus(deferMs: Long = 0L) {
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
                        if (deferMs > 0L) {
                            delay(deferMs)
                            if (visit !== visitStatus || sessionEpoch != serverRepository.sessionEpoch.value ||
                                serverRepository.currentUser?.id != userId
                            ) {
                                return@launchIO
                            }
                        }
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
                        if (accepted.isNotEmpty()) visit.version.incrementAndGet()
                        visit.checked.addAll(shown.keys)
                        if (accepted.isEmpty()) return@launchIO
                        _state.update { s ->
                            if (visit !== visitStatus || sessionEpoch != serverRepository.sessionEpoch.value ||
                                serverRepository.currentUser?.id != userId || !s.isStreaming ||
                                s.items is ApiRequestPager<*> || s.items.none { it != null && it.id in accepted }
                            ) {
                                return@update s
                            }
                            // Prefer the version-cached VerifiedList overlay so === object identity holds across All/Movies/Shows!
                            val cached = localSelection(s, s.itemFilter, s.quickList)
                            if (cached != null) {
                                return@update s.copy(items = cached.items)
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
                collectionDetailsMemory.forgetItem(this.itemId)
                // An answer from before this change must not replace it
                statusJob?.cancel()
                refreshCollection()
            } else if (current.items !is ApiRequestPager<*> && !current.viewOptions.separateTypes) {
                // A streaming list (NEW, Popular, Trending, Top 10) is a plain list with no page to fetch again: show the
                // server's answer on the card. Until 2026-11-25 nothing changed, so "Mark as unwatched" seemed to do nothing
                if (current.isStreaming && sessionEpoch == serverRepository.sessionEpoch.value) {
                    visitStatus.changes[itemId] = userData
                    visitStatus.version.incrementAndGet()
                }
                _state.update { s ->
                    if (s.items is ApiRequestPager<*> || s.viewOptions.separateTypes) {
                        s
                    } else {
                        val cached = localSelection(s, s.itemFilter, s.quickList)
                        if (cached != null) {
                            s.copy(items = cached.items)
                        } else {
                            s.copy(items = s.items.map { if (it != null && it.id == itemId) it.withUserData(userData) else it })
                        }
                    }
                }
            } else if (position != null) {
                collectionDetailsMemory.forgetItem(this.itemId)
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
                _state.update { it.copy(collection = collection, statusKnown = true) }
            }
        }

        fun canDelete(
            item: BaseItem,
            appPreferences: AppPreferences,
        ): Boolean {
            val current = state.value
            if (!current.verified && item.id == current.collection?.id) return false
            return mediaManagementService.canDelete(item, appPreferences)
        }

        fun deleteItem(
            item: BaseItem,
            position: RowColumn?,
        ) {
            deleteItem(context, mediaManagementService, item) {
                collectionDetailsMemory.forgetItem(itemId)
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
                val current = state.value
                val collection = current.collection
                if (item.id == collection?.id) {
                    if (current.isStreaming && AppTheme.isNeon) {
                        if (lastSubmittedBackdropId != null) {
                            lastSubmittedBackdropId = null
                            backdropService.clearBackdrop()
                        }
                        return@launchDefault
                    }
                    if (lastSubmittedBackdropId == collection.id) return@launchDefault
                    lastSubmittedBackdropId = collection.id
                    // Always show the collection's backdrop if requested
                    backdropService.submit(collection, pauseFirst = false)
                } else if (current.viewOptions.cardViewOptions.showDetails) {
                    lastSubmittedBackdropId = item.id
                    backdropService.submit(item)
                } else {
                    lastSubmittedBackdropId = null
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

            private const val NON_STREAMING_PAGE_SIZE = 48
            private const val RECHECK_DEFER_MS = 150L
            private const val THEME_SONG_DEFER_MS = 300L
            private const val STATUS_WAIT_MS = 3_000L

            private val NonStreamingHeaderFields =
                listOf(
                    ItemFields.TAGS,
                    ItemFields.OVERVIEW,
                    ItemFields.GENRES,
                    ItemFields.TAGLINES,
                    ItemFields.CAN_DELETE,
                    ItemFields.PROVIDER_IDS,
                )

            private val NonStreamingGridFields = SlimItemFields.filterNot { it == ItemFields.OVERVIEW }

            private val PREBUILD_QUICK_LISTS =
                listOf(
                    StreamingQuickList.POPULAR,
                    StreamingQuickList.TRENDING,
                    StreamingQuickList.TOP_10,
                )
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
    /** True once the server header lookup has confirmed this collection for the active session. */
    val verified: Boolean = false,
    /** Whether [collection]'s watched and favourite state is the server's answer, not a tile's or a guess. */
    val statusKnown: Boolean = true,
) {
    val isStreaming: Boolean
        get() = BuildConfig.FLAVOR == "weaselfin" && collection?.data?.let(StreamingCollections::isStreamingCollection) == true

    /** Whether only the titles failed to load, so [CollectionViewModel.retry] can ask for them again */
    val canRetry: Boolean
        get() = collection != null && verified
}

/** A reply can outlive a type selection, but never a return from playback or another page. */
private class VisitStatus {
    val changes = ConcurrentHashMap<UUID, UserItemDataDto>()
    val checked: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
    val version = AtomicLong(0L)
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

/** Keep the full order for each type before taking the first ten, with version-cached status overlays. */
private class VerifiedList(
    val userId: UUID,
    private val items: List<BaseItem>,
    val total: Int,
    private val quickList: StreamingQuickList,
    val reusable: () -> Boolean,
    prePartitioned: Map<BaseItemKind, List<BaseItem>>? = null,
) {
    private val all = items.limited(quickList)
    private val byType: Map<BaseItemKind, List<BaseItem>> =
        if (prePartitioned != null) {
            if (quickList == StreamingQuickList.TOP_10) {
                prePartitioned.mapValues { it.value.limited(quickList) }
            } else {
                prePartitioned
            }
        } else {
            items.groupBy { it.type }.mapValues { it.value.limited(quickList) }
        }

    private var cachedVisit: VisitStatus? = null
    private var cachedVersion: Long = -1L
    private var overlaidAll: List<BaseItem> = all
    private var overlaidByType: Map<BaseItemKind, List<BaseItem>> = byType
    private var overlaidReplaced: Map<UUID, BaseItem> = emptyMap()

    private fun ensureOverlayLocked(visit: VisitStatus) {
        val version = visit.version.get()
        if (cachedVisit === visit && cachedVersion == version) return
        val changes = visit.changes
        if (changes.isEmpty()) {
            cachedVisit = visit
            cachedVersion = version
            overlaidAll = all
            overlaidByType = byType
            overlaidReplaced = emptyMap()
            return
        }
        val snapshot = HashMap(changes)
        val replaced = HashMap<UUID, BaseItem>(snapshot.size * 2)

        fun applyTo(source: List<BaseItem>): List<BaseItem> {
            var copy: ArrayList<BaseItem>? = null
            for (i in source.indices) {
                val item = source[i]
                val updated =
                    replaced[item.id] ?: snapshot[item.id]?.let { data ->
                        item.withUserData(data).also { replaced[item.id] = it }
                    }
                if (updated != null) {
                    if (copy == null) copy = ArrayList(source)
                    copy[i] = updated
                }
            }
            return copy ?: source
        }

        val nextAll = applyTo(all)
        val nextByType = HashMap<BaseItemKind, List<BaseItem>>(byType.size * 2)
        for ((kind, list) in byType) {
            nextByType[kind] = applyTo(list)
        }
        cachedVisit = visit
        cachedVersion = version
        overlaidAll = nextAll
        overlaidByType = nextByType
        overlaidReplaced = replaced
    }

    fun selected(
        types: List<BaseItemKind>?,
        visit: VisitStatus,
    ): List<BaseItem> {
        if (visit.changes.isEmpty()) {
            return when {
                types.isNullOrEmpty() -> all
                types.size == 1 -> byType[types.first()].orEmpty()
                else -> items.filter { it.type in types }.limited(quickList)
            }
        }
        synchronized(this) {
            ensureOverlayLocked(visit)
            return when {
                types.isNullOrEmpty() -> overlaidAll
                types.size == 1 -> overlaidByType[types.first()].orEmpty()
                else -> items.filter { it.type in types }.limited(quickList).map { overlaidReplaced[it.id] ?: it }
            }
        }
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
    val wideImages: Boolean,
)

private val StreamingDefaultSort = SortAndDirection(ItemSortBy.PREMIERE_DATE, SortOrder.DESCENDING)

private val StreamingViewOptions =
    CollectionViewOptions(
        separateTypes = false,
        cardViewOptions = ViewOptions(showTitles = true),
    )
