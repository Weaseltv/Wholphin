package com.github.damontecres.wholphin.ui.components

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.HomeRowViewOptions
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.BackdropService
import com.github.damontecres.wholphin.services.FavoriteWatchManager
import com.github.damontecres.wholphin.services.HomeFreshness
import com.github.damontecres.wholphin.services.JustWatchRowService
import com.github.damontecres.wholphin.services.MediaManagementService
import com.github.damontecres.wholphin.services.NavDrawerService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.services.RecommendedRowsMemory
import com.github.damontecres.wholphin.services.SavedLibraryRows
import com.github.damontecres.wholphin.services.ServerReportService
import com.github.damontecres.wholphin.services.StreamingCollections
import com.github.damontecres.wholphin.services.StreamingOrderService
import com.github.damontecres.wholphin.services.StreamingServicesCache
import com.github.damontecres.wholphin.services.SuggestionService
import com.github.damontecres.wholphin.services.SuggestionsResource
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.services.WeaselHomeRows
import com.github.damontecres.wholphin.services.deleteItem
import com.github.damontecres.wholphin.ui.data.RowColumn
import com.github.damontecres.wholphin.ui.launchDefault
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.showToast
import com.github.damontecres.wholphin.ui.toBaseItems
import com.github.damontecres.wholphin.ui.util.ResArgStringProvider
import com.github.damontecres.wholphin.ui.util.ResStringProvider
import com.github.damontecres.wholphin.util.ApiRequestPager
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.RequestHandler
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import timber.log.Timber
import java.util.UUID

@HiltViewModel(assistedFactory = RecommendedViewModel.Factory::class)
class RecommendedViewModel
    @AssistedInject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val api: ApiClient,
        val serverRepository: ServerRepository,
        val navigationManager: NavigationManager,
        private val userPreferencesService: UserPreferencesService,
        private val favoriteWatchManager: FavoriteWatchManager,
        private val backdropService: BackdropService,
        private val mediaManagementService: MediaManagementService,
        private val suggestionService: SuggestionService,
        private val justWatchRowService: JustWatchRowService,
        private val streamingOrderService: StreamingOrderService,
        private val streamingServices: StreamingServicesCache,
        private val rowsMemory: RecommendedRowsMemory,
        private val savedLibraryRows: SavedLibraryRows,
        private val drawer: NavDrawerService,
        private val kidContentGuard: KidContentGuard,
        val serverReportService: ServerReportService,
        @Assisted private val parentId: UUID,
        @Assisted("suggestionsType") private val suggestionsType: BaseItemKind,
        @Assisted private val recommendedRows: List<RecommendedRow<*>>,
        @Assisted private val viewOptions: HomeRowViewOptions,
        /** Movies or shows for the streaming services' Top 10 rows; null for libraries without them. */
        @Assisted("serviceTop10Type") private val serviceTop10Type: BaseItemKind?,
    ) : ViewModel() {
        @AssistedFactory
        interface Factory {
            fun create(
                parentId: UUID,
                @Assisted("suggestionsType") suggestionsType: BaseItemKind,
                recommendedRows: List<RecommendedRow<*>>,
                viewOptions: HomeRowViewOptions,
                @Assisted("serviceTop10Type") serviceTop10Type: BaseItemKind?,
            ): RecommendedViewModel
        }

        private val _state = MutableStateFlow(RecommendedState())
        val state: StateFlow<RecommendedState> = _state

        /** The rows this library shows, before Suggestions. */
        private var shownRows: List<RecommendedRow<*>> = recommendedRows

        /** Where [rowsMemory] keeps this page; null for a kid session, which is never remembered */
        private var memoryKey: String? = null

        private val epoch = serverRepository.sessionEpoch.value
        private val owner = serverRepository.currentUser
        val currentSession: Boolean
            get() {
                if (epoch != serverRepository.sessionEpoch.value || owner == null) return false
                val user = serverRepository.currentUser ?: return false
                return owner.id == user.id && owner.serverId == user.serverId && owner.rowId == user.rowId &&
                    owner.policyState == user.policyState && owner.maxParentalRating == user.maxParentalRating
            }

        private class Refresh(
            val started: Long,
            val changes: Long,
            val settings: Pair<Int, Boolean>?,
        ) {
            var main = false
            var rowLimit = 0
            var enableRewatching = false
            var coreCount = 0
            var servicesAttached = false
            var services: List<Pair<String, String>> = emptyList()
            val keptRows = mutableSetOf<Int>()

            /** The viewer was told these are saved rows because the server didn't answer */
            var told = false
            val verified = mutableMapOf<Int, RecommendedRowsMemory.VerifiedRow>()
        }

        private var refresh: Refresh? = null
        private var refreshJob: Job? = null
        private var diskSaveJob: Job? = null
        private val nearRow = MutableStateFlow(0)
        private val serviceSlots = Semaphore(2)

        init {
            viewModelScope.launch {
                serverRepository.sessionEpoch.first { it != epoch }
                refreshJob?.cancel()
                diskSaveJob?.cancel()
                synchronized(this@RecommendedViewModel) {
                    memoryKey = null
                    _state.value = RecommendedState()
                }
            }
        }

        fun savedPosition(rows: List<HomeRowLoadingState> = state.value.rows): RowColumn? {
            val (index, id) = memoryKey?.let(rowsMemory::selection) ?: return null
            val row = rows.getOrNull(index) as? HomeRowLoadingState.Success ?: return null
            if (row.items is ApiRequestPager<*>) return null
            val column = row.items.indexOfFirst { it?.id == id }
            return if (column < 0) null else RowColumn(index, column)
        }

        /**
         * A drawer return can show attached cards before StateFlow resumes. Check the rows the
         * view actually holds against the latest adult snapshot, including work completed while
         * hidden. Retaining the view doesn't extend any row's freshness. On return,
         * init rechecks every expired row as it would on a newly created page.
         */
        @Synchronized
        internal fun canReuseFromMenu(displayed: RecommendedState): Boolean {
            val key = memoryKey ?: return false
            if (!PerfFeatures.navigation || !currentSession || displayed.loading != LoadingState.Success ||
                state.value.loading != LoadingState.Success
            ) {
                return false
            }
            val user = serverRepository.currentUser ?: return false
            if (isKidOrUnknown(user) || user.accessToken.isNullOrBlank() || owner?.accessToken != user.accessToken ||
                serverRepository.currentServer?.id != user.serverId || serverRepository.currentUserDto?.id != user.id
            ) {
                return false
            }
            val page = rowsMemory.get(key) ?: return false
            val now = rowsMemory.nanoTime()
            val mark = HomeFreshness.mark()
            var populated = false
            displayed.rows.forEachIndexed { index, row ->
                if (row is HomeRowLoadingState.Success && row.items.isNotEmpty()) {
                    if (page.rows.getOrNull(index) !== row || state.value.rows.getOrNull(index) !== row ||
                        page.verified[index]?.canKeepView(now, mark) != true
                    ) {
                        return false
                    }
                    populated = true
                }
            }
            return populated
        }

        @Synchronized
        internal fun pauseOffStack() {
            refreshJob?.cancel()
        }

        fun approaching(
            index: Int,
            column: Int,
            rows: List<HomeRowLoadingState> = state.value.rows,
        ) {
            val row = rows.getOrNull(index) as? HomeRowLoadingState.Success
            val id = row?.items?.getOrNull(column)?.id
            if (id != null) memoryKey?.let { rowsMemory.rememberSelection(it, index, id) }
            nearRow.update { maxOf(it, index) }
        }

        @Synchronized
        fun init(preferences: UserPreferences? = null) {
            if (!currentSession) return
            val token = PerfTrace.token()
            PerfTrace.stage("library_rows_start", token)
            val fast = PerfFeatures.navigation
            val settings =
                preferences?.appPreferences?.homePagePreferences?.takeIf { fast }?.let {
                    it.maxItemsPerRow to it.enableRewatchingNextUp
                }
            val changes = HomeFreshness.mark()
            val now = rowsMemory.nanoTime()
            val last = refresh
            val current = state.value
            val sameContext = last != null && last.changes == changes && last.settings == settings
            if (sameContext && refreshJob?.isActive == true &&
                (
                    current.loading == LoadingState.Loading ||
                        (
                            current.loading == LoadingState.Success && (!fast || memoryKey != null) &&
                                now - (last.verified.values.minOfOrNull { it.startedNanos } ?: last.started) in
                                0 until RecommendedRowsMemory.REUSE_NANOS
                        )
                )
            ) {
                PerfTrace.stage("library_rows_active", token)
                return
            }
            if (sameContext && current.loading == LoadingState.Success && (!fast || memoryKey != null) &&
                last.servicesAttached && current.rows.isNotEmpty()
            ) {
                val allFresh =
                    current.rows.indices.all { i ->
                        current.rows[i] is HomeRowLoadingState.Success &&
                            last.verified[i]?.isFresh(now, changes) == true
                    }
                if (allFresh) {
                    PerfTrace.stage("library_rows_active", token)
                    return
                }
                if (fast && last.coreCount in 1..current.rows.size &&
                    (0 until last.coreCount).all { i ->
                        current.rows[i] is HomeRowLoadingState.Success &&
                            last.verified[i]?.isFresh(now, changes) == true
                    } &&
                    (last.coreCount until current.rows.size).all { i ->
                        val row = current.rows[i]
                        row is HomeRowLoadingState.Loading ||
                            (row is HomeRowLoadingState.Success && last.verified[i]?.isFresh(now, changes) == true)
                    }
                ) {
                    // All visible/verified rows are still fresh; only resume lazy waiters for distant service rows
                    // that pauseOffStack() cancelled without re-fetching library/service metadata or touching _state.
                    refreshJob?.cancel()
                    val pendingServices =
                        last.services.mapIndexedNotNull { i, (code, _) ->
                            val index = last.coreCount + i
                            val row = current.rows.getOrNull(index)
                            if (row is HomeRowLoadingState.Loading) Triple(index, code, row.title) else null
                        }
                    if (pendingServices.isNotEmpty()) {
                        refreshJob =
                            viewModelScope.launch(WholphinDispatchers.IO) {
                                pendingServices.forEach { (index, code, title) ->
                                    launch {
                                        fetchServiceRowWhenInReach(last, index, code, title, fast = true)
                                    }
                                }
                            }
                    }
                    PerfTrace.stage("library_rows_active", token)
                    return
                }
            }
            refreshJob?.cancel()
            val load = Refresh(now, changes, settings)
            refresh = load
            refreshJob =
                viewModelScope.launch(WholphinDispatchers.IO) {
                    val options =
                        if (fast &&
                            settings == null
                        ) {
                            userPreferencesService.getCurrent().appPreferences.homePagePreferences
                        } else {
                            null
                        }
                    val limit = settings?.first ?: options?.maxItemsPerRow
                    val enableRewatching = settings?.second ?: options?.enableRewatchingNextUp
                    val key =
                        memoryKey()?.let {
                            if (fast) "${it}_${suggestionsType}_${limit}_$enableRewatching" else it
                        }
                    ensureActive()
                    val rowLimit =
                        limit ?: userPreferencesService.flow
                            .first()
                            .appPreferences.homePagePreferences.maxItemsPerRow
                    val rewatching = enableRewatching ?: false
                    var remembered = key?.let(rowsMemory::get)
                    if (remembered == null && key != null && fast) {
                        val user = serverRepository.currentUser
                        val policy = serverRepository.currentUserDto?.policy
                        if (user != null) {
                            val saved =
                                savedLibraryRows.read(
                                    user = user,
                                    policy = policy,
                                    parentId = parentId,
                                    maxItemsPerRow = rowLimit,
                                    enableRewatchingNextUp = rewatching,
                                )
                            if (saved != null) {
                                val diskRows = saved.rows.map { it.toRow() }
                                if (diskRows.any { it is HomeRowLoadingState.Success && it.items.isNotEmpty() }) {
                                    remembered =
                                        RecommendedRowsMemory.Page(
                                            rows = diskRows,
                                            mainLibraryRows = saved.mainLibraryRows,
                                            verified = emptyMap(),
                                        )
                                }
                            }
                        }
                    }
                    synchronized(this@RecommendedViewModel) {
                        if (!currentSession || refresh !== load) return@launch
                        memoryKey = key
                        load.rowLimit = rowLimit
                        load.enableRewatching = rewatching
                        if (remembered != null) {
                            shownRows = mainRows(remembered.mainLibraryRows)
                            remembered.rows.forEachIndexed { index, row ->
                                if (row is HomeRowLoadingState.Success) load.keptRows.add(index)
                            }
                            PerfTrace.stage("library_rows_restored", token)
                            setStateIfChanged(RecommendedState(LoadingState.Success, remembered.rows))
                        } else {
                            PerfTrace.stage("library_rows_cold", token)
                            setStateIfChanged(RecommendedState(LoadingState.Loading))
                        }
                    }
                    val main = serviceTop10Type != null && isMainLibrary()
                    ensureActive()
                    val rows = mainRows(main)
                    val core =
                        rows.map { HomeRowLoadingState.Loading(ResStringProvider(it.title)) } +
                            HomeRowLoadingState.Loading(ResStringProvider(R.string.suggestions))
                    val matches =
                        remembered != null && remembered.mainLibraryRows == main &&
                            core.indices.all { remembered.rows.getOrNull(it)?.title == core[it].title }
                    synchronized(this@RecommendedViewModel) {
                        if (!currentSession || refresh !== load) return@launch
                        load.main = main
                        load.coreCount = core.size
                        shownRows = rows
                        if (!matches) {
                            load.keptRows.clear()
                            setStateIfChanged(RecommendedState(LoadingState.Loading, core))
                        } else if (fast && remembered != null) {
                            remembered.verified.filterTo(load.verified) { (index, stamp) ->
                                remembered.reusable(index, now, changes, stamp.serviceCode)
                            }
                        }
                    }

                    fun reuse(
                        index: Int,
                        code: String? = null,
                    ): Boolean = fast && matches && remembered?.reusable(index, now, changes, code) == true
                    if (core.indices.any { reuse(it) }) PerfTrace.stage("library_rows_reused", token)

                    // Prioritize the first two rows (Just Released / Just Added) so lower rows and
                    // streaming service discovery don't starve the first paint on cold misses.
                    val priorityIndices =
                        rows.indices.filter { it <= 1 || rows[it].title in MAIN_LIBRARY_ROWS }.toSet()
                    val priorityGate = CompletableDeferred<Unit>()
                    if (priorityIndices.isEmpty() || priorityIndices.any { reuse(it) }) {
                        priorityGate.complete(Unit)
                    }

                    rows.forEachIndexed { index, row ->
                        if (reuse(index)) return@forEachIndexed
                        val isPriority = index in priorityIndices
                        launch {
                            if (!isPriority) priorityGate.await()
                            val title = ResStringProvider(row.title)
                            val result =
                                try {
                                    val items = execute(row, rowLimit)
                                    HomeRowLoadingState.Success(title, items, viewOptions, showViewMore = items.size >= rowLimit)
                                } catch (ex: CancellationException) {
                                    throw ex
                                } catch (ex: Exception) {
                                    HomeRowLoadingState.Error(title, null, ex)
                                }
                            setRow(load, index, result)
                            if (isPriority) priorityGate.complete(Unit)
                        }
                    }
                    if (!reuse(rows.size)) {
                        launch {
                            priorityGate.await()
                            fetchSuggestions(load, rows.size, limit)
                        }
                    }
                    // Service discovery never holds up Just Released, Just Added or Suggestions.
                    if (main) priorityGate.await()
                    val services = if (main) streamingServices() else emptyList()
                    ensureActive()
                    val titles = services.map { ResArgStringProvider(R.string.recommended_title_on_service, it.second) }
                    synchronized(this@RecommendedViewModel) {
                        if (!currentSession || refresh !== load) return@launch
                        load.services = services
                        load.servicesAttached = true
                        val tail =
                            titles.mapIndexed { i, title ->
                                val index = core.size + i
                                val kept =
                                    state.value.rows.getOrNull(index)?.takeIf {
                                        it.title == title && (!fast || remembered?.verified?.get(index)?.serviceCode == services[i].first)
                                    }
                                if (kept == null) {
                                    load.keptRows.remove(index)
                                    load.verified.remove(index)
                                }
                                kept ?: HomeRowLoadingState.Loading(title)
                            }
                        val next = settled(state.value.rows.take(core.size) + tail)
                        setStateIfChanged(next)
                        if (!fast || remembered?.rows != state.value.rows) remember(load)
                    }
                    services.forEachIndexed { i, (code, _) ->
                        val index = core.size + i
                        if (remembered?.rows?.getOrNull(index)?.title == titles[i] && reuse(index, code)) return@forEachIndexed
                        launch {
                            fetchServiceRowWhenInReach(load, index, code, titles[i], fast)
                        }
                    }
                }
        }

        private suspend fun fetchServiceRowWhenInReach(
            load: Refresh,
            index: Int,
            code: String,
            title: com.github.damontecres.wholphin.ui.util.StringProvider,
            fast: Boolean,
        ) {
            // Only a few service rows ahead of the viewer. Skip empty rows in the distance.
            combine(nearRow, state) { focus, page ->
                if (fast) {
                    serviceRowInReach(page.rows, focus, index)
                } else {
                    page.rows.take(index).drop(focus).count {
                        !it.completed || (it is HomeRowLoadingState.Success && it.items.isNotEmpty())
                    } <= 4
                }
            }.first { it }
            val result =
                try {
                    val items =
                        serviceSlots.withPermit {
                            justWatchRowService.serviceTop10(userId(), code, serviceTop10Type == BaseItemKind.MOVIE)
                        }
                    HomeRowLoadingState.Success(title, items, viewOptions, showViewMore = false)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    HomeRowLoadingState.Error(title, null, ex)
                }
            setRow(load, index, result, code)
        }

        private fun setStateIfChanged(next: RecommendedState) {
            if (!PerfFeatures.navigation || _state.value != next) {
                _state.value = next
            }
        }

        private fun settled(rows: List<HomeRowLoadingState>): RecommendedState {
            val usable = rows.any { it is HomeRowLoadingState.Success && it.items.isNotEmpty() }
            val loading =
                when {
                    usable -> {
                        LoadingState.Success
                    }

                    rows.any { !it.completed } -> {
                        LoadingState.Loading
                    }

                    else -> {
                        LoadingState.Error(
                            rows.filterIsInstance<HomeRowLoadingState.Error>().firstOrNull()?.localizedMessage
                                ?: context.getString(R.string.no_results),
                        )
                    }
                }
            return RecommendedState(loading, rows)
        }

        /** The library's own rows: Movies' and TV Shows' short list when [mainLibrary], else all of them */
        private fun mainRows(mainLibrary: Boolean): List<RecommendedRow<*>> =
            if (mainLibrary) recommendedRows.filter { it.title in MAIN_LIBRARY_ROWS } else recommendedRows

        /** Adults only, like the saved Home in the speed plan: a kid's rows follow rules that can change between visits */
        private suspend fun memoryKey(): String? =
            try {
                val server = serverRepository.currentServer
                val user = serverRepository.currentUser
                if (server == null || user == null || kidContentGuard.currentPolicy() != null ||
                    (
                        PerfFeatures.navigation && (
                            isKidOrUnknown(user) || user.accessToken.isNullOrBlank() ||
                                server.id != user.serverId || serverRepository.currentUserDto?.id != user.id
                        )
                    )
                ) {
                    null
                } else {
                    "$epoch-${server.id}_${user.id}_$parentId"
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Not remembering the rows of %s", parentId)
                null
            }

        /** Publish and snapshot together so slower siblings cannot put an older page back over a newer one. */
        private suspend fun setRow(
            load: Refresh,
            index: Int,
            result: HomeRowLoadingState,
            serviceCode: String? = null,
            verified: Boolean = true,
        ) {
            currentCoroutineContext().ensureActive()
            synchronized(this) {
                val old = state.value.rows
                if (!currentSession || refresh !== load || index !in old.indices || old[index].title != result.title) return
                val status =
                    (result as? HomeRowLoadingState.Error)?.exception?.let { error ->
                        generateSequence(error) { it.cause }.filterIsInstance<InvalidStatusException>().firstOrNull()?.status
                    }
                // Signed out: nothing on the page can load
                if (result is HomeRowLoadingState.Error && status == 401) {
                    memoryKey?.let(rowsMemory::forget)
                    memoryKey = null
                    refresh = null
                    refreshJob?.cancel()
                    diskSaveJob?.cancel()
                    _state.value = RecommendedState(LoadingState.Error(result.localizedMessage))
                    return
                }
                val refused = status == 403
                // The titles it had before go too, here and from the page kept for the next visit
                if (refused) memoryKey?.let(rowsMemory::forget)
                if (result !is HomeRowLoadingState.Success && index in load.keptRows && !refused) {
                    if (result is HomeRowLoadingState.Error && serviceCode == null && !load.told) {
                        load.told = true
                        viewModelScope.launch { showToast(context, context.getString(R.string.pinned_server_error)) }
                    }
                    return
                }
                load.keptRows.remove(index)
                if (PerfFeatures.navigation && verified && result is HomeRowLoadingState.Success) {
                    load.verified[index] = RecommendedRowsMemory.VerifiedRow(load.started, load.changes, serviceCode)
                } else {
                    load.verified.remove(index)
                }
                if (!PerfFeatures.navigation || old[index] != result) {
                    setStateIfChanged(settled(old.toMutableList().apply { set(index, result) }))
                }
                remember(load)
            }
        }

        /** Keep the page as it is now for the next visit, once it is showing */
        private fun remember(load: Refresh) {
            val key = memoryKey ?: return
            val current = state.value
            if (PerfFeatures.navigation && current.loading is LoadingState.Error &&
                current.rows.all { it is HomeRowLoadingState.Success && it.items.isEmpty() }
            ) {
                rowsMemory.forget(key)
                return
            }
            if (current.loading != LoadingState.Success) return
            // A row that pages through the server lives only as long as this page, so it can't be shown again later
            if (current.rows.any { it is HomeRowLoadingState.Success && it.items is ApiRequestPager<*> }) return
            val sanitized = current.rows.map { if (it is HomeRowLoadingState.Error) HomeRowLoadingState.Loading(it.title) else it }
            rowsMemory.put(
                key,
                RecommendedRowsMemory.Page(
                    // A row that failed is asked for again next time instead of showing its error first
                    rows = sanitized,
                    mainLibraryRows = load.main,
                    verified = load.verified.toMap(),
                ),
            )
            if (PerfFeatures.navigation && load.verified.isNotEmpty() && load.rowLimit > 0) {
                val user = serverRepository.currentUser
                val policy = serverRepository.currentUserDto?.policy
                if (user != null && !isKidOrUnknown(user)) {
                    val limit = load.rowLimit
                    val rewatching = load.enableRewatching
                    val main = load.main
                    diskSaveJob?.cancel()
                    diskSaveJob =
                        viewModelScope.launch(WholphinDispatchers.IO) {
                            delay(DISK_SAVE_DEBOUNCE_MS)
                            savedLibraryRows.save(
                                user = user,
                                policy = policy,
                                parentId = parentId,
                                maxItemsPerRow = limit,
                                enableRewatchingNextUp = rewatching,
                                mainLibraryRows = main,
                                rows = sanitized,
                                stillValid = {
                                    currentSession &&
                                        memoryKey == key &&
                                        serverRepository.currentUser == user &&
                                        serverRepository.currentUserDto?.policy == policy
                                },
                            )
                        }
                }
            }
        }

        private fun userId(): UUID {
            if (!currentSession) throw CancellationException("Library session changed")
            return requireNotNull(owner).id
        }

        /** Whether this is Movies or TV Shows, rather than Stand Up Comedy or Sports. */
        private suspend fun isMainLibrary(): Boolean =
            BuildConfig.FLAVOR == "weaselfin" &&
                try {
                    val known =
                        drawer.state.value.allLibraries
                            .firstOrNull { it.itemId == parentId }
                    if (known != null) {
                        WeaselHomeRows.isMainLibrary(known.name, known.collectionType)
                    } else {
                        val library = api.userLibraryApi.getItem(itemId = parentId).content
                        WeaselHomeRows.isMainLibrary(library.name.orEmpty(), library.collectionType)
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.w(ex, "Couldn't read library %s", parentId)
                    false
                }

        /**
         * The member's streaming services with lists, in their Streaming Services order, as (JustWatch code,
         * name) pairs. The server says which collection has which lists.
         */
        private suspend fun streamingServices(): List<Pair<String, String>> =
            try {
                val userId = userId()
                // Only each service's id and name are used here: Home's recent answer does, or else the light version
                val sorted = streamingOrderService.sort(userId, streamingServices.get(api, userId, namesOnly = true))
                if (sorted.isEmpty()) return emptyList()
                val codes = justWatchRowService.serviceCodes(userId)
                sorted.mapNotNull { service ->
                    val name = service.name ?: return@mapNotNull null
                    val code = StreamingCollections.justWatch(service.id, name, codes)?.code ?: return@mapNotNull null
                    code to name
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Couldn't read the streaming services")
                emptyList()
            }

        private suspend fun <T> execute(
            row: RecommendedRow<T>,
            limit: Int?,
        ): List<BaseItem?> =
            if (limit != null) {
                val request = row.handler.prepare(row.request, 0, limit, false)
                row.handler
                    .execute(api, request)
                    .toBaseItems(api, true)
            } else {
                ApiRequestPager(
                    api,
                    row.request,
                    row.handler,
                    viewModelScope,
                    useSeriesForPrimary = true,
                ).init()
            }

        private suspend fun fetchSuggestions(
            load: Refresh,
            index: Int,
            rowLimit: Int?,
        ) {
            val limit =
                rowLimit ?: userPreferencesService
                    .getCurrent()
                    .appPreferences.homePagePreferences.maxItemsPerRow
            val title = ResStringProvider(R.string.suggestions)
            try {
                suggestionService.getSuggestionsFlow(parentId, suggestionsType).collect { resource ->
                    val result =
                        when (resource) {
                            SuggestionsResource.Loading -> {
                                HomeRowLoadingState.Loading(title)
                            }

                            SuggestionsResource.Empty -> {
                                HomeRowLoadingState.Success(title, emptyList(), viewOptions, showViewMore = false)
                            }

                            is SuggestionsResource.Success -> {
                                HomeRowLoadingState.Success(title, resource.items, viewOptions, showViewMore = resource.items.size >= limit)
                            }
                        }
                    // Empty can also be an intermediate WorkManager state before a suggestion refresh starts.
                    setRow(load, index, result, verified = resource is SuggestionsResource.Success)
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.e(ex, "Failed to fetch suggestions")
                setRow(load, index, HomeRowLoadingState.Error(title, null, ex))
            }
        }

        fun refreshItem(
            position: RowColumn,
            itemId: UUID,
        ) {
            viewModelScope.launchIO {
                val row = state.value.rows.getOrNull(position.row)
                if (row is HomeRowLoadingState.Success) {
                    (row.items as? ApiRequestPager<*>)?.refreshItem(position.column, itemId)
                }
            }
        }

        fun setWatched(
            position: RowColumn,
            itemId: UUID,
            watched: Boolean,
        ) {
            viewModelScope.launchIO {
                if (!currentSession) return@launchIO
                favoriteWatchManager.setWatched(itemId, watched)
                refreshItem(position, itemId)
            }
        }

        fun setFavorite(
            position: RowColumn,
            itemId: UUID,
            watched: Boolean,
        ) {
            viewModelScope.launchIO {
                if (!currentSession) return@launchIO
                favoriteWatchManager.setFavorite(itemId, watched)
                refreshItem(position, itemId)
            }
        }

        fun updateBackdrop(item: BaseItem) {
            viewModelScope.launchIO {
                if (currentSession) backdropService.submit(item)
            }
        }

        /** The remote Play key bypasses details. Never resume from a fallback row that is awaiting refresh. */
        internal suspend fun playbackFor(
            index: Int,
            selected: BaseItem,
        ): Destination.Playback? {
            if (!currentSession) return null
            val fresh =
                synchronized(this) {
                    val row = state.value.rows.getOrNull(index) as? HomeRowLoadingState.Success
                    val stamp = refresh?.verified?.get(index)
                    if (stamp?.isFresh(rowsMemory.nanoTime(), HomeFreshness.mark()) == true) {
                        row?.items?.firstOrNull { it?.id == selected.id }
                    } else {
                        null
                    }
                }
            val item =
                fresh ?: withContext(WholphinDispatchers.IO) {
                    if (!currentSession) return@withContext null
                    try {
                        BaseItem(api.userLibraryApi.getItem(selected.id).content)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (_: Exception) {
                        null
                    }
                }
            return item?.takeIf { currentSession && it.id == selected.id && it.playable }?.let { Destination.Playback(it) }
        }

        fun deleteItem(
            position: RowColumn,
            item: BaseItem,
        ) {
            if (!currentSession) return
            deleteItem(context, mediaManagementService, item) {
                viewModelScope.launchDefault {
                    val row = state.value.rows.getOrNull(position.row)
                    if (row is HomeRowLoadingState.Success) {
                        (row.items as? ApiRequestPager<*>)?.refreshPagesAfter(position.column)
                    }
                }
            }
        }

        fun canDelete(
            item: BaseItem,
            appPreferences: AppPreferences,
        ): Boolean = mediaManagementService.canDelete(item, appPreferences)

        fun onClickViewMore(
            position: RowColumn,
            row: HomeRowLoadingState.Success,
        ) {
            if (!currentSession) return
            if (position.row in shownRows.indices) {
                val recommendedRow = shownRows[position.row] as RecommendedRow<Any>
                navigationManager.navigateTo(
                    Destination.ItemGrid(
                        title = row.title,
                        request = recommendedRow.request,
                        requestHandler = recommendedRow.handler,
                        initialPosition = row.items.size,
                        viewOptions =
                            ViewOptions(
                                aspectRatio = viewOptions.aspectRatio,
                            ),
                    ),
                )
            } else {
                // Suggestions
                navigationManager.navigateTo(
                    Destination.ItemGrid(
                        title = row.title,
                        request =
                            GetItemsRequest(
                                ids = row.items.mapNotNull { it?.id },
                            ),
                        requestHandler = GetItemsRequestHandler,
                        initialPosition = row.items.size,
                        viewOptions =
                            ViewOptions(
                                aspectRatio = viewOptions.aspectRatio,
                            ),
                    ),
                )
            }
        }
    }

/** Keep the four-row lookahead without allocating two lists per waiting service on every emission. */
internal fun serviceRowInReach(
    rows: List<HomeRowLoadingState>,
    focus: Int,
    index: Int,
): Boolean {
    var ahead = 0
    for (i in focus until minOf(index, rows.size)) {
        val row = rows[i]
        if (!row.completed || (row is HomeRowLoadingState.Success && row.items.isNotEmpty())) {
            ahead++
            if (ahead > 4) return false
        }
    }
    return true
}

/** The rows Movies and TV Shows keep from their library's list, before Suggestions and the Top 10 rows. */
private val MAIN_LIBRARY_ROWS = setOf(R.string.recently_released, R.string.recently_added)
private const val DISK_SAVE_DEBOUNCE_MS = 300L

data class RecommendedState(
    val loading: LoadingState = LoadingState.Pending,
    val rows: List<HomeRowLoadingState> = emptyList(),
)

data class RecommendedRow<T>(
    val title: Int,
    val handler: RequestHandler<T>,
    val request: T,
)
