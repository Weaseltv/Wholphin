package com.github.damontecres.wholphin.ui.search

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.DiscoverItem
import com.github.damontecres.wholphin.data.model.SeerrItemType
import com.github.damontecres.wholphin.kids.ProfileKind
import com.github.damontecres.wholphin.kids.isStaleSession
import com.github.damontecres.wholphin.kids.profileKind
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.updateSearchPreferences
import com.github.damontecres.wholphin.services.FavoriteWatchManager
import com.github.damontecres.wholphin.services.KeyValueService
import com.github.damontecres.wholphin.services.MediaManagementService
import com.github.damontecres.wholphin.services.NavDrawerService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.services.SearchIndexService
import com.github.damontecres.wholphin.services.SearchLookupService
import com.github.damontecres.wholphin.services.SeerrKidGuard
import com.github.damontecres.wholphin.services.SeerrService
import com.github.damontecres.wholphin.services.ServerReportService
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.services.deleteItem
import com.github.damontecres.wholphin.services.searchProfile
import com.github.damontecres.wholphin.ui.SlimItemFields
import com.github.damontecres.wholphin.ui.components.ContextMenuProvider
import com.github.damontecres.wholphin.ui.components.VoiceInputManager
import com.github.damontecres.wholphin.ui.components.baseItemKinds
import com.github.damontecres.wholphin.ui.data.RowColumn
import com.github.damontecres.wholphin.ui.isNotNullOrBlank
import com.github.damontecres.wholphin.ui.launchDefault
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.showToast
import com.github.damontecres.wholphin.ui.toBaseItems
import com.github.damontecres.wholphin.util.ExceptionHandler
import com.github.damontecres.wholphin.util.FuzzySearch
import com.github.damontecres.wholphin.util.SearchRelevance
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.personsApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class SearchViewModel
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        val api: ApiClient,
        val navigationManager: NavigationManager,
        val appPreferences: DataStore<AppPreferences>,
        private val seerrService: SeerrService,
        val voiceInputManager: VoiceInputManager,
        val userPreferencesService: UserPreferencesService,
        private val serverRepository: ServerRepository,
        private val favoriteWatchManager: FavoriteWatchManager,
        private val mediaManagementService: MediaManagementService,
        private val serverReportService: ServerReportService,
        private val keyValueService: KeyValueService,
        private val navDrawerService: NavDrawerService,
        private val searchIndexService: SearchIndexService,
        private val lookups: SearchLookupService,
    ) : ViewModel(),
        ContextMenuProvider {
        val seerrActive =
            seerrService.active.stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = false,
            )

        @Volatile private var profile = if (PerfFeatures.search) serverRepository.searchProfile() else null
        private val _state = MutableStateFlow(SearchState(epoch = profile?.epoch, discoverEnabled = !PerfFeatures.search))
        val state: StateFlow<SearchState> = _state
        val position = MutableStateFlow(RowColumn(0, 0))

        @Volatile private var currentQuery: String? = null

        @Volatile private var generation = 0L

        @Volatile private var combinedMode = false

        private var userLibraryTypes: Set<BaseItemKind> = emptySet()

        /** A movies, shows or collections section ([type] null: combined results) shown before the title index was ready. */
        private class Unindexed(
            val type: BaseItemKind?,
            val query: String,
            val types: List<BaseItemKind>,
            val items: List<BaseItem>,
        )

        private val unindexed = MutableStateFlow<List<Unindexed>>(emptyList())

        private val sections = mutableMapOf<BaseItemKind?, Job>()
        private var coordinatorJob: Job? = null
        private val refreshed = mutableMapOf<UUID, BaseItem>()
        private var sectionTypes = emptyList<BaseItemKind>()
        private var discoverJob: Job? = null
        private val discoverPermit = Semaphore(1)
        private val filters = Mutex()

        init {
            if (PerfFeatures.search) {
                viewModelScope.launch {
                    serverRepository.sessionEpoch.collectLatest {
                        val next = serverRepository.searchProfile()
                        if (next != profile) {
                            cancelSearch()
                            currentQuery = null
                            profile = next
                            userLibraryTypes = emptySet()
                            position.value = RowColumn(0, 0)
                            _state.value = SearchState(edit = generation, epoch = next?.epoch, discoverEnabled = false)
                        }
                        observeLibraries()
                    }
                }
                viewModelScope.launch { seerrActive.collect { updateDiscover() } }
            } else {
                viewModelScope.launchIO {
                    searchIndexService.index.collect { if (it != null) addIndexMatchesWhenReady() }
                }
                viewModelScope.launchDefault { observeLibraries() }
            }
        }

        private suspend fun observeLibraries() {
            val member = serverRepository.currentUser?.id
            val defaultExcludes = if (BuildConfig.FLAVOR == "weaselfin") listOf(BaseItemKind.BOX_SET) else emptyList()
            val defaultDiscover = BuildConfig.FLAVOR != "weaselfin"
            val excludedSearchableTypes =
                member?.let { userId ->
                    try {
                        keyValueService
                            .get<List<BaseItemKind>>(
                                userId,
                                EXCLUDED_SEARCHABLE_TYPES_KEY,
                                defaultExcludes,
                            ).firstOrNull()
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.e(ex, "Error occurred fetching excluded search types")
                        defaultExcludes
                    }
                } ?: defaultExcludes
            val discoverEnabled =
                member?.let { userId ->
                    try {
                        keyValueService
                            .get(
                                userId,
                                INCLUDE_DISCOVER_KEY,
                                defaultDiscover,
                            ).firstOrNull()
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.e(ex, "Error occurred fetching excluded search types")
                        defaultDiscover
                    }
                } ?: defaultDiscover
            if (PerfFeatures.search && profile != serverRepository.searchProfile()) return
            _state.update {
                it.copy(discoverEnabled = discoverEnabled, excludedSearchableTypes = excludedSearchableTypes)
            }
            if (PerfFeatures.search) updateDiscover()
            // A SEARCH intent can arrive before the navigation libraries load.
            // Observe their types so the initial empty snapshot cannot permanently
            // hide Movie, Series and Episode search. Preserve exclusions on refresh.
            navDrawerService.state
                .map { nav -> nav.allLibraries.flatMap { it.collectionType.baseItemKinds }.toSet() }
                .distinctUntilChanged()
                .collectLatest { libraryTypes ->
                    if (PerfFeatures.search && profile != serverRepository.searchProfile()) return@collectLatest
                    userLibraryTypes = libraryTypes
                    val firstSnapshot = state.value.possibleSearchableTypes.isEmpty()
                    val previousTypes = state.value.includedSearchableTypes
                    val searchableTypes = determineSearchableTypes(state.value.excludedSearchableTypes)
                    val possibleSearchableTypes = determineSearchableTypes(emptyList())
                    _state.update {
                        it.copy(
                            includedSearchableTypes = searchableTypes,
                            possibleSearchableTypes = possibleSearchableTypes,
                            results = searchableTypes.associateWith { type -> it.results[type] ?: SearchResult.NoQuery },
                        )
                    }
                    warmIndex(searchableTypes)
                    if ((previousTypes != searchableTypes || (PerfFeatures.search && firstSnapshot)) && currentQuery.isNotNullOrBlank()) {
                        search(currentQuery, combinedMode, force = true)
                    }
                }
        }

        private fun determineSearchableTypes(excludedSearchableTypes: List<BaseItemKind>): List<BaseItemKind> {
            val searchableTypes =
                allSearchableTypes.filter {
                    val excluded = excludedSearchableTypes.contains(it)
                    // Only include if there's a relevant, accessible library
                    val hasLibrary = userLibraryTypes.contains(it)
                    when (it) {
                        // No library type for person
                        BaseItemKind.PERSON -> !excluded

                        else -> hasLibrary && !excluded
                    }
                }
            return searchableTypes
        }

        /**
         * Invalidate outstanding results at the edit, before waiting for a typing pause.
         * Non-blank edits immediately show [SearchResult.Searching] with zero network calls.
         */
        fun editing(query: String) {
            if (!PerfFeatures.search) {
                if (currentQuery != query) search("", combinedMode)
                return
            }
            val owner = profile
            if (owner != serverRepository.searchProfile()) return
            if (query.isBlank()) {
                val old = state.value
                val hasActiveState =
                    currentQuery.isNotNullOrBlank() ||
                        old.combinedResults != SearchResult.NoQuery ||
                        old.seerrResults != SearchResult.NoQuery ||
                        old.results.values.any { it != SearchResult.NoQuery }
                if (hasActiveState) {
                    cancelSearch()
                    currentQuery = ""
                    val ticket = generation
                    _state.update {
                        it.copy(
                            edit = ticket,
                            trace = PerfTrace.token(),
                            results = it.includedSearchableTypes.associateWith { SearchResult.NoQuery },
                            combinedResults = SearchResult.NoQuery,
                            seerrResults = SearchResult.NoQuery,
                        )
                    }
                }
                return
            }
            if (currentQuery == query) return
            cancelSearch()
            currentQuery = ""
            val ticket = generation
            val waiting = if (owner != null) SearchResult.Searching else SearchResult.NoQuery
            _state.update { old ->
                old.copy(
                    edit = ticket,
                    trace = PerfTrace.token(),
                    results = old.includedSearchableTypes.associateWith { waiting },
                    combinedResults = waiting,
                    seerrResults = SearchResult.NoQuery,
                )
            }
        }

        /**
         * Let the current edit use the typing pause for local work only. The field owns this scope,
         * so corrections, submit, voice and leaving the screen also cancel the speculative scan.
         * A cold index or a busy worker must never postpone the server search past the ordinary pause.
         * A [whole] edit ([isWholeEdit]) starts after [WHOLE_EDIT_DELAY_MS], or once ranks of an index
         * already in memory are ready. Letter-by-letter typing adapts its pause using the local index
         * rank (`hasExactTitle` / `hasMidWordExtension`) while keeping zero intermediate prefix leaks.
         */
        internal suspend fun typed(
            query: String,
            combined: Boolean,
            whole: Boolean = false,
            stillCurrent: () -> Boolean,
        ) = coroutineScope {
            val owner = profile
            val trace = PerfTrace.token()
            val types = state.value.includedSearchableTypes.filter { it in FuzzySearch.TYPES }
            var prepared: SearchRanking? = null
            // A whole edit waits for ranking work only, never for an index still being read or fetched.
            val readyIndex =
                owner?.let { searchIndexService.index.value?.takeIf { idx -> idx.holds(it.serverId, it.userId, types) } }
            val indexed = readyIndex != null
            val trimmed = query.trim()
            val scan =
                if (owner != null && types.isNotEmpty() && query != currentQuery && trimmed.length >= 2) {
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            val titles =
                                readyIndex
                                    ?: searchIndexService.index.first { it?.holds(owner.serverId, owner.userId, types) == true }!!
                            PerfTrace.stage("search_index_ready", trace)
                            rankTitles(titles, types, query, trace)?.let { prepared = SearchRanking(titles, query, types, it) }
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (_: Exception) {
                            // Preparing matches during typing is optional. The edit still owns a normal search.
                            PerfTrace.stage("search_rank_failed", trace)
                        }
                    }
                } else {
                    null
                }
            val pause = searchDelayMs(query)
            if (whole) {
                PerfTrace.stage("search_whole_edit", trace)
                delay(WHOLE_EDIT_DELAY_MS)
                if (indexed && scan != null) withTimeoutOrNull(pause - WHOLE_EDIT_DELAY_MS) { scan.join() }
            } else if (trimmed.length < 3 || query.last().isWhitespace() || scan == null) {
                delay(if (trimmed.length >= 3) TYPING_NON_EXACT_DELAY_MS else pause)
            } else {
                // Measure adaptive pause from input time while overlapping the local ranking pass.
                val atExact = launch { delay(TYPING_EXACT_DELAY_MS) }
                val atMidWord = launch { delay(TYPING_EXACT_MID_WORD_DELAY_MS) }
                val atNonExact = launch { delay(TYPING_NON_EXACT_DELAY_MS) }
                try {
                    withTimeoutOrNull(TYPING_NON_EXACT_DELAY_MS) { scan.join() }
                    val ranked = prepared?.ranked
                    val target =
                        adaptiveSearchDelayMs(
                            query = query,
                            hasExactTitle = ranked?.hasExactTitle == true,
                            hasMidWordExtension = ranked?.hasMidWordExtension == true,
                        )
                    when (target) {
                        TYPING_EXACT_DELAY_MS -> atExact.join()
                        TYPING_EXACT_MID_WORD_DELAY_MS -> atMidWord.join()
                        else -> atNonExact.join()
                    }
                } finally {
                    atExact.cancel()
                    atMidWord.cancel()
                    atNonExact.cancel()
                }
            }
            scan?.cancel()
            if (!stillCurrent() || owner != profile) return@coroutineScope
            if (prepared != null) PerfTrace.stage("search_rank_prepared", trace)
            searchCurrent(query, combined, force = false, prepared = prepared, fromTyped = true)
        }

        @Synchronized
        fun search(
            query: String?,
            combined: Boolean = false,
            force: Boolean = false,
        ) {
            if (PerfFeatures.search) {
                searchCurrent(query.orEmpty(), combined, force)
                return
            }
            if (currentQuery == query && combinedMode == combined && !force) {
                return
            }
            generation++
            currentQuery = query
            combinedMode = combined
            unindexed.value = emptyList()
            dropEarlierSearches()
            if (query.isNotNullOrBlank()) {
                PerfTrace.stage("search_start")
                _state.update {
                    it.copy(
                        edit = generation,
                        trace = PerfTrace.token(),
                        results = it.includedSearchableTypes.associateWith { SearchResult.Searching },
                        combinedResults = SearchResult.Searching,
                    )
                }
                if (combined) {
                    searchCombined(query)
                } else {
                    state.value.includedSearchableTypes.forEach { type ->
                        searchType(query, type)
                    }
                }
                searchSeerr(query)
            } else {
                _state.update {
                    it.copy(
                        results = it.includedSearchableTypes.associateWith { SearchResult.NoQuery },
                        combinedResults = SearchResult.NoQuery,
                        // Its request may just have been dropped mid-flight, which would leave it "searching"
                        seerrResults = SearchResult.NoQuery,
                    )
                }
            }
        }

        private fun cancelSearch() {
            generation++
            refreshed.clear()
            coordinatorJob?.cancel()
            coordinatorJob = null
            sections.values.forEach { it.cancel() }
            sections.clear()
            sectionTypes = emptyList()
            discoverJob?.cancel()
            discoverJob = null
        }

        internal fun isCurrent(edit: Long): Boolean =
            !PerfFeatures.search || (edit == generation && profile?.current(serverRepository) == true)

        /** Called on Main, the same dispatcher on which ServerRepository publishes a session change. */
        private fun searchCurrent(
            query: String,
            combined: Boolean,
            force: Boolean,
            prepared: SearchRanking? = null,
            fromTyped: Boolean = false,
        ) {
            val owner = profile
            if (owner != serverRepository.searchProfile()) return
            val types = state.value.includedSearchableTypes
            val changed = query != currentQuery
            if (!changed && combinedMode == combined && !force && types == sectionTypes) return
            if (changed) {
                cancelSearch()
                currentQuery = query
            }
            // Changing presentation only replaces library sections. An identical Requests lookup can finish.
            combinedMode = combined
            val active = query.isNotBlank() && owner != null
            val wanted = if (combined) listOf(null) else types
            // Filter changes leave unaffected rows (including their pending lookups) alone.
            sections.keys.toList().forEach {
                if (it !in wanted || (it == null && types != sectionTypes)) sections.remove(it)?.cancel()
            }
            sectionTypes = types
            val ticket = generation
            val waiting = if (active) SearchResult.Searching else SearchResult.NoQuery
            if (active) PerfTrace.stage("search_start")
            _state.update { old ->
                old.copy(
                    edit = ticket,
                    trace = PerfTrace.token(),
                    results =
                        types.associateWith { type ->
                            when {
                                combined -> SearchResult.NoQuery
                                type in sections -> old.results[type] ?: waiting
                                else -> waiting
                            }
                        },
                    combinedResults =
                        when {
                            !combined -> SearchResult.NoQuery
                            null in sections -> old.combinedResults
                            else -> waiting
                        },
                    seerrResults = if (changed) SearchResult.NoQuery else old.seerrResults,
                )
            }
            if (!active || state.value.possibleSearchableTypes.isEmpty()) return
            val coordinator =
                if (sections.isEmpty()) {
                    coordinatorJob?.cancel()
                    val indexedTypes = types.filter { it in FuzzySearch.TYPES }
                    val readyIndex =
                        searchIndexService.index.value?.takeIf {
                            indexedTypes.isNotEmpty() && it.holds(owner.serverId, owner.userId, indexedTypes)
                        }
                    SearchPhaseCoordinator(
                        profile = owner,
                        query = query,
                        indexedTypes = indexedTypes,
                        readyIndex = readyIndex,
                        prepared = prepared,
                        rankIfUnprepared = !fromTyped,
                        lookups = lookups,
                    ).also { coord ->
                        coordinatorJob = coord.start(viewModelScope)
                    }
                } else {
                    null
                }
            wanted.forEach { type ->
                if (type in sections) return@forEach
                sections[type] =
                    viewModelScope.launch {
                        SearchSection(
                            owner,
                            query,
                            if (type == null) types else listOf(type),
                            combined,
                            lookups,
                            searchIndexService.index,
                        ) { result ->
                            if (isActive && isCurrent(ticket)) {
                                val latest =
                                    if (refreshed.isEmpty() || result !is SearchResult.Success) {
                                        result
                                    } else {
                                        result.copy(items = result.items.map { item -> item?.let { refreshed[it.id] ?: it } })
                                    }
                                publish(ticket, type, latest)
                            }
                        }.run(prepared, coordinator)
                    }
            }
            if (force && state.value.seerrResults is SearchResult.Error && discoverJob?.isActive != true) {
                discoverJob = null
            }
            updateDiscover()
        }

        /** Search again for the library sections that failed or are missing the server's own matches */
        fun retryFailed() {
            val query = currentQuery ?: return
            if (PerfFeatures.search) {
                val shown = state.value
                sections.keys.toList().forEach { type ->
                    val result = if (type == null) shown.combinedResults else shown.results[type]
                    if (result.failed) sections.remove(type)?.cancel()
                }
            }
            search(query, combinedMode, force = true)
        }

        /** Requests is independent of all library lookups, including on a slow sign-in or a retry. */
        private fun updateDiscover() {
            val owner = profile
            val query = currentQuery

            fun allowed(): Boolean {
                if (owner == null || !owner.current(serverRepository) || !state.value.discoverEnabled || !seerrActive.value) return false
                if (BuildConfig.FLAVOR != "weaselfin") return true
                if (BuildConfig.KID_PROFILES_ENABLED && serverRepository.currentUser?.profileKind != ProfileKind.ADULT) return false
                return SeerrKidGuard.isConfirmedAdult(owner.userId, serverRepository.currentUserDto)
            }
            if (query.isNullOrBlank() || !allowed()) {
                discoverJob?.cancel()
                discoverJob = null
                _state.update { it.copy(seerrResults = SearchResult.NoQuery) }
                return
            }
            // A cancelled permit waiter has no result. A successful lookup remains reusable for this edit.
            if (discoverJob?.isCancelled == false) return
            val ticket = generation
            val trace = state.value.trace
            _state.update { it.copy(seerrResults = SearchResult.Searching) }
            discoverJob =
                viewModelScope.launch {
                    val result =
                        try {
                            PerfTrace.stage("search_discover_start", trace)
                            val items =
                                withContext(WholphinDispatchers.IO) {
                                    discoverPermit.withPermit {
                                        if (!allowed()) throw CancellationException()
                                        seerrService
                                            .search(query)
                                            .filter { it.mediaType == "movie" || it.mediaType == "tv" }
                                            .distinctBy { it.mediaType to it.id }
                                            .map {
                                                ensureActive()
                                                seerrService.createDiscoverItem(it)
                                            }
                                    }
                                }
                            SearchResult.SuccessSeerr(items)
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            SearchResult.Error(ex)
                        }
                    ensureActive()
                    if (ticket == generation && allowed()) {
                        PerfTrace.stage("search_discover_ready", trace)
                        _state.update { it.copy(seerrResults = result) }
                    }
                }
        }

        /**
         * Speed plan 18e (2026-11): the requests of the search now showing. A search already sent used to keep running
         * when a newer one started, and its late answer could land on top of the newer results. Starting a search (or
         * clearing the box) now drops the earlier one's requests.
         */
        private val searchJobs = mutableListOf<Job>()

        private fun dropEarlierSearches() =
            synchronized(searchJobs) {
                searchJobs.forEach { it.cancel() }
                searchJobs.clear()
            }

        private fun Job.ofThisSearch() {
            synchronized(searchJobs) { searchJobs += this }
        }

        private fun searchType(
            query: String,
            type: BaseItemKind,
        ) {
            val ticket = generation
            val trace = PerfTrace.token()
            viewModelScope
                .launchIO {
                    try {
                        val indexTypes = listOf(type).filter { it in FuzzySearch.TYPES }
                        val indexed = indexMatchesAsync(query, indexTypes)
                        if (indexed != null) {
                            launch {
                                val first = indexed.await().all
                                if (first.isNotEmpty()) publish(ticket, type, SearchResult.Success(first), onlyIfWaiting = true)
                            }
                        }
                        PerfTrace.stage("search_server_start", trace)
                        val items: List<BaseItem> =
                            when (type) {
                                BaseItemKind.PERSON -> {
                                    api.personsApi
                                        .getPersons(
                                            searchTerm = query,
                                            fields = SlimItemFields,
                                            limit = SEARCH_LIMIT,
                                        ).toBaseItems(api, false)
                                }

                                else -> {
                                    val request =
                                        GetItemsRequest(
                                            searchTerm = query,
                                            recursive = true,
                                            includeItemTypes = listOf(type),
                                            fields = SlimItemFields,
                                            limit = SEARCH_LIMIT,
                                            enableTotalRecordCount = false,
                                        )
                                    api.itemsApi.getItems(request).toBaseItems(api, false)
                                }
                            }
                        PerfTrace.stage("search_server_ready", trace)
                        val sorted =
                            items.sortedWith(
                                compareBy<BaseItem> { SearchRelevance.score(it, query) },
                            )
                        ensureActive()
                        if (indexed != null && !indexed.isCompleted && sorted.isNotEmpty()) {
                            publish(ticket, type, SearchResult.Success(sorted), onlyIfWaiting = true)
                        }
                        val results = indexed?.let { FuzzySearch.merge(it.await(), sorted) { item -> item.id } } ?: sorted
                        Timber.v("Search finished for %s, %s results", type, results.size)
                        ensureActive()
                        publish(ticket, type, SearchResult.Success(results))
                        if (indexed == null && generation == ticket) addIndexMatchesLater(type, query, indexTypes, sorted)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.e(ex, "Exception searching for $type")
                        publish(ticket, type, SearchResult.Error(ex), onlyIfWaiting = true)
                    }
                }.ofThisSearch()
        }

        private fun searchCombined(query: String) {
            val ticket = generation
            val trace = PerfTrace.token()
            viewModelScope
                .launch(ExceptionHandler() + WholphinDispatchers.IO) {
                    try {
                        Timber.v("Starting searchCombined")
                        val types = state.value.includedSearchableTypes
                        val indexTypes = types.filter { it in FuzzySearch.TYPES }
                        val indexed = indexMatchesAsync(query, indexTypes)
                        if (indexed != null) {
                            launch {
                                val first = indexed.await().all
                                if (first.isNotEmpty()) publish(ticket, null, SearchResult.Success(first), onlyIfWaiting = true)
                            }
                        }
                        val request =
                            GetItemsRequest(
                                searchTerm = query,
                                recursive = true,
                                includeItemTypes = types,
                                fields = SlimItemFields,
                                limit = SEARCH_LIMIT,
                            )

                        PerfTrace.stage("search_server_start", trace)
                        val result = api.itemsApi.getItems(request).content
                        PerfTrace.stage("search_server_ready", trace)
                        val items =
                            result.items.map {
                                BaseItem(it, false)
                            }
                        val sorted =
                            items.sortedWith(
                                compareBy<BaseItem> { SearchRelevance.score(it, query) },
                            )
                        ensureActive()
                        if (indexed != null && !indexed.isCompleted && sorted.isNotEmpty()) {
                            publish(ticket, null, SearchResult.Success(sorted), onlyIfWaiting = true)
                        }
                        val results = indexed?.let { FuzzySearch.merge(it.await(), sorted) { item -> item.id } } ?: sorted
                        Timber.v("searchCombined complete %s results", results.size)
                        ensureActive()
                        publish(ticket, null, SearchResult.Success(results))
                        if (indexed == null && generation == ticket) addIndexMatchesLater(null, query, indexTypes, sorted)
                    } catch (ex: CancellationException) {
                        // Dropped for a newer search: not an error to show
                        throw ex
                    } catch (ex: Exception) {
                        Timber.e(ex, "Exception in combined search")
                        publish(ticket, null, SearchResult.Error(ex), onlyIfWaiting = true)
                    }
                }.ofThisSearch()
        }

        /** Get the member's title index ready for the movie, show and collection sections Search shows. */
        private fun warmIndex(types: List<BaseItemKind>) {
            val user = serverRepository.currentUser ?: return
            searchIndexService.warm(user.serverId, user.id, types.filter { it in FuzzySearch.TYPES }.toSet())
        }

        /** The member's title index, if it's ready and holds [types]. */
        private fun readyIndex(types: List<BaseItemKind>): SearchIndexService.Index? {
            val user = serverRepository.currentUser ?: return null
            return searchIndexService.index.value?.takeIf { it.holds(user.serverId, user.id, types) }
        }

        /**
         * Start fetching the title index's matches for [query] among [types] alongside the server's
         * search (owner, 2026-10-16). Null when there are none of those types or the index isn't ready:
         * search never waits for it.
         */
        private fun CoroutineScope.indexMatchesAsync(
            query: String,
            types: List<BaseItemKind>,
        ): Deferred<FuzzySearch.Ranked<BaseItem>>? {
            if (types.isEmpty()) return null
            val index = readyIndex(types)
            if (index == null) {
                PerfTrace.stage("search_index_wait")
                return null
            }
            return async { indexMatches(index, query, types) }
        }

        /**
         * The title index's matches for [query] among [types], best first, fetched by ID with the fields
         * and images the sections' own search uses. Titles the member can't see don't come back.
         */
        private suspend fun indexMatches(
            index: SearchIndexService.Index,
            query: String,
            types: List<BaseItemKind>,
        ): FuzzySearch.Ranked<BaseItem> =
            try {
                val trace = PerfTrace.token()
                PerfTrace.stage("search_index_ready", trace)
                PerfTrace.stage("search_rank_start", trace)
                val ranked = FuzzySearch.rank(index.entries.filter { it.type in types }, query)
                PerfTrace.stage("search_rank_ready", trace)
                val byId =
                    coroutineScope {
                        // One request per type, so even combined results keep the URL short
                        ranked.all
                            .groupBy { it.type }
                            .values
                            .map { entries ->
                                async {
                                    PerfTrace.stage("search_ids_start", trace)
                                    api.itemsApi
                                        .getItems(
                                            GetItemsRequest(
                                                userId = index.userId,
                                                ids = entries.map { it.id },
                                                fields = SlimItemFields,
                                                enableTotalRecordCount = false,
                                            ),
                                        ).content.items
                                        .also { PerfTrace.stage("search_ids_ready", trace) }
                                }
                            }.awaitAll()
                            .flatten()
                            .associateBy { it.id }
                    }
                // The server returns them in its own order, so put them back in ranked order
                ranked.mapNotNull { entry -> byId[entry.id]?.let { BaseItem.from(it, api, false) } }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                // The server's results still show
                Timber.w(ex, "Couldn't fetch the title index's matches")
                FuzzySearch.Ranked(emptyList(), emptyList())
            }

        /** Add the title index's matches to a section shown with only the server's [items], once the index is ready. */
        private fun addIndexMatchesLater(
            type: BaseItemKind?,
            query: String,
            types: List<BaseItemKind>,
            items: List<BaseItem>,
        ) {
            if (types.isEmpty()) return
            unindexed.update { it + Unindexed(type, query, types, items) }
            // In case the index became ready during the search
            addIndexMatchesWhenReady()
        }

        private fun addIndexMatchesWhenReady() {
            val user = serverRepository.currentUser ?: return
            val index = searchIndexService.index.value ?: return
            var ready: List<Unindexed> = emptyList()
            unindexed.update { sections ->
                ready = sections.filter { index.holds(user.serverId, user.id, it.types) }
                sections - ready.toSet()
            }
            val ticket = generation
            ready.forEach { section ->
                viewModelScope
                    .launchIO {
                        val indexed = indexMatches(index, section.query, section.types)
                        if (indexed.all.isEmpty() || section.query != currentQuery) return@launchIO
                        val result = SearchResult.Success(FuzzySearch.merge(indexed, section.items) { it.id })
                        ensureActive()
                        if ((section.type == null) == combinedMode) publish(ticket, section.type, result)
                    }.ofThisSearch()
            }
        }

        private fun publish(
            ticket: Long,
            type: BaseItemKind?,
            result: SearchResult,
            onlyIfWaiting: Boolean = false,
        ) {
            val first = result is SearchResult.Success && result.items.isNotEmpty()
            var trace: Long? = null
            _state.update { state ->
                val previous = if (type == null) state.combinedResults else state.results[type]
                if (generation != ticket || (onlyIfWaiting && previous != SearchResult.Searching)) return
                trace = state.trace.takeIf { first && (previous !is SearchResult.Success || previous.items.isEmpty()) }
                if (type == null) {
                    state.copy(combinedResults = result)
                } else {
                    state.copy(results = state.results + (type to result))
                }
            }
            // One first verified match per section, before the UI binds and draws the card.
            if (trace != null) {
                val stage =
                    when (type) {
                        null -> "search_combined_match"
                        BaseItemKind.MOVIE -> "search_movie_match"
                        BaseItemKind.SERIES -> "search_series_match"
                        BaseItemKind.EPISODE -> "search_episode_match"
                        BaseItemKind.PERSON -> "search_person_match"
                        BaseItemKind.BOX_SET -> "search_collection_match"
                        else -> "search_other_match"
                    }
                PerfTrace.stage(stage, trace)
            }
        }

        /** One section's results (the Compose UI changed a snapshot map in place; this replaces the state) */
        private fun setResult(
            type: BaseItemKind,
            result: SearchResult,
        ) {
            _state.update { it.copy(results = it.results + (type to result)) }
        }

        fun setCombinedResults(enabled: Boolean) {
            viewModelScope.launchIO {
                appPreferences.updateData {
                    it.updateSearchPreferences {
                        combinedSearchResults = enabled
                    }
                }
            }
        }

        fun setVoiceSearchButtonVisible(visible: Boolean) {
            viewModelScope.launchIO {
                appPreferences.updateData {
                    it.updateSearchPreferences {
                        showVoiceSearchButton = visible
                    }
                }
            }
        }

        private fun searchSeerr(query: String) {
            viewModelScope
                .launchIO {
                    if (seerrActive.first() && state.value.discoverEnabled) {
                        _state.update { it.copy(seerrResults = SearchResult.Searching) }
                        val results =
                            seerrService
                                .search(query)
                                .map { seerrService.createDiscoverItem(it) }
                                .filter { it.type == SeerrItemType.MOVIE || it.type == SeerrItemType.TV }
                        ensureActive()
                        _state.update { it.copy(seerrResults = SearchResult.SuccessSeerr(results)) }
                    }
                }.ofThisSearch()
        }

        init {
            addCloseable(voiceInputManager)
        }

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
                    refreshItem(item.id)
                }
            }
        }

        private suspend fun refreshItem(itemId: UUID) {
            try {
                if (PerfFeatures.search) {
                    val ticket = generation
                    if (!isCurrent(ticket)) return
                    val item = BaseItem(api.userLibraryApi.getItem(itemId).content)
                    currentCoroutineContext().ensureActive()
                    withContext(WholphinDispatchers.Main) {
                        if (!isCurrent(ticket) || item.id != itemId) return@withContext

                        // A merge may have moved the card since the menu opened.
                        fun replace(result: SearchResult): SearchResult {
                            if (result !is SearchResult.Success) return result
                            val index = result.items.indexOfFirst { it?.id == itemId }
                            if (index < 0) return result
                            refreshed[itemId] = item
                            return result.copy(items = result.items.toMutableList().apply { set(index, item) })
                        }
                        _state.update { state ->
                            state.copy(
                                combinedResults = replace(state.combinedResults),
                                results = state.results.mapValues { replace(it.value) },
                            )
                        }
                    }
                    return
                }
                val position = position.value
                val searchResult =
                    if (combinedMode) {
                        state.value.combinedResults
                    } else {
                        state.value.includedSearchableTypes.getOrNull(position.row)?.let {
                            state.value.results[it]
                        }
                    } ?: return
                val items = (searchResult as? SearchResult.Success)?.items ?: return

                Timber.v("Item refresh: position=%s", position)
                val item = items.getOrNull(position.column)
                // Exact item deleted (eg a movie) or deleted item was within the series
                if (item != null && item.id == itemId) {
                    val newItem =
                        api.userLibraryApi
                            .getItem(item.id)
                            .content
                            .let { BaseItem(it) }
                    val newList =
                        SearchResult.Success(
                            items.toMutableList().apply {
                                set(position.column, newItem)
                            },
                        )
                    if (combinedMode) {
                        _state.update {
                            it.copy(
                                combinedResults = newList,
                            )
                        }
                    } else {
                        state.value.includedSearchableTypes.getOrNull(position.row)?.let { type ->
                            setResult(type, newList)
                        }
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.e(ex, "Error refreshing item %s", itemId)
                if (!ex.isStaleSession()) showToast(context, "Error refreshing")
            }
        }

        override fun setWatched(
            position: Int,
            itemId: UUID,
            played: Boolean,
        ) {
            viewModelScope.launch(ExceptionHandler() + WholphinDispatchers.IO) {
                favoriteWatchManager.setWatched(itemId, played)
                refreshItem(itemId)
            }
        }

        override fun setFavorite(
            position: Int,
            itemId: UUID,
            favorite: Boolean,
        ) {
            viewModelScope.launch(ExceptionHandler() + WholphinDispatchers.IO) {
                favoriteWatchManager.setFavorite(itemId, favorite)
                refreshItem(itemId)
            }
        }

        override fun isAdministrator(): Boolean = serverRepository.currentUserDto?.policy?.isAdministrator == true

        override fun sendReportFor(itemId: UUID) = serverReportService.sendMediaReportFor(itemId)

        fun onClickExcludeSearchableType(type: BaseItemKind) {
            val owner = profile
            updateFilter { member ->
                try {
                    val state = state.value
                    val updateSearch: Boolean
                    val newExcludes =
                        state.excludedSearchableTypes.toMutableList().apply {
                            if (type in this) {
                                updateSearch = true
                                remove(type)
                            } else {
                                // If combined, need to update, otherwise just hide the newly excluded results
                                updateSearch = combinedMode
                                add(type)
                            }
                        }
                    Timber.v("newExcludes=%s", newExcludes)
                    member?.let { userId ->
                        keyValueService.save(userId, EXCLUDED_SEARCHABLE_TYPES_KEY, newExcludes)
                    }
                    if (PerfFeatures.search && owner != serverRepository.searchProfile()) return@updateFilter
                    val searchableTypes = determineSearchableTypes(newExcludes)
                    _state.update {
                        it.copy(
                            includedSearchableTypes = searchableTypes,
                            excludedSearchableTypes = newExcludes,
                        )
                    }
                    warmIndex(searchableTypes)
                    if ((updateSearch || PerfFeatures.search) && currentQuery.isNotNullOrBlank()) {
                        Timber.d("Need to update search")
                        search(currentQuery, combinedMode, true)
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.e(ex, "Exception toggling %s", type)
                    if (!ex.isStaleSession()) showToast(context, "An error occurred: ${ex.localizedMessage}")
                }
            }
        }

        fun onClickExcludeDiscover() {
            val owner = profile
            updateFilter { member ->
                try {
                    val newIncludeDiscover = state.value.discoverEnabled.not()
                    Timber.v("newIncludeDiscover=%s", newIncludeDiscover)
                    member?.let { userId ->
                        keyValueService.save(userId, INCLUDE_DISCOVER_KEY, newIncludeDiscover)
                    }
                    if (PerfFeatures.search && owner != serverRepository.searchProfile()) return@updateFilter
                    _state.update {
                        it.copy(
                            discoverEnabled = newIncludeDiscover,
                        )
                    }
                    if (PerfFeatures.search) {
                        updateDiscover()
                    } else if (newIncludeDiscover) {
                        currentQuery?.takeIf { it.isNotNullOrBlank() }?.let { query ->
                            searchSeerr(query)
                        }
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.e(ex, "Exception discover")
                    showToast(context, "An error occurred: ${ex.localizedMessage}")
                }
            }
        }

        private fun updateFilter(block: suspend (UUID?) -> Unit) {
            val epoch = serverRepository.sessionEpoch.value
            viewModelScope.launch {
                filters.withLock {
                    if (epoch != serverRepository.sessionEpoch.value) return@withLock
                    if (PerfFeatures.search && profile != serverRepository.searchProfile()) return@withLock
                    block(serverRepository.currentUser?.id)
                }
            }
        }

        companion object {
            private const val EXCLUDED_SEARCHABLE_TYPES_KEY = "excludedSearchableTypes"
            private const val INCLUDE_DISCOVER_KEY = "searchIncludeDiscover"
        }
    }

sealed interface SearchResult {
    data object NoQuery : SearchResult

    data object Searching : SearchResult

    data class Error(
        val ex: Exception,
    ) : SearchResult

    data class Success(
        val items: List<BaseItem?>,
        val awaitingIndex: Boolean = false,
        /** The server's own search failed, so these are only the title index's matches */
        val incomplete: Boolean = false,
    ) : SearchResult

    data class SuccessSeerr(
        val items: List<DiscoverItem>,
    ) : SearchResult
}

/** Nothing, or not everything, could be loaded */
internal val SearchResult?.failed: Boolean
    get() = this is SearchResult.Error || (this is SearchResult.Success && incomplete)

data class SearchState(
    val edit: Long = 0L,
    val epoch: Long? = null,
    val trace: Long? = null,
    val results: Map<BaseItemKind, SearchResult> = emptyMap(),
    val seerrResults: SearchResult = SearchResult.NoQuery,
    val combinedResults: SearchResult = SearchResult.NoQuery,
    val possibleSearchableTypes: List<BaseItemKind> = emptyList(),
    val includedSearchableTypes: List<BaseItemKind> = emptyList(),
    val excludedSearchableTypes: List<BaseItemKind> = emptyList(),
    val discoverEnabled: Boolean = true,
)

private val allSearchableTypes =
    listOf(
        BaseItemKind.MOVIE,
        BaseItemKind.SERIES,
        BaseItemKind.EPISODE,
        BaseItemKind.BOX_SET,
        BaseItemKind.PERSON,
        BaseItemKind.MUSIC_VIDEO,
        BaseItemKind.PLAYLIST,
        BaseItemKind.VIDEO,
        BaseItemKind.PHOTO,
        BaseItemKind.PHOTO_ALBUM,
    )

internal const val SEARCH_LIMIT = 50
