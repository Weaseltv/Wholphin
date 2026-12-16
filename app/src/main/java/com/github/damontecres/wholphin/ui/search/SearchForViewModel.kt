package com.github.damontecres.wholphin.ui.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.services.SearchLookupService
import com.github.damontecres.wholphin.services.SearchProfile
import com.github.damontecres.wholphin.services.searchProfile
import com.github.damontecres.wholphin.ui.DEFAULT_PAGE_SIZE
import com.github.damontecres.wholphin.ui.SlimItemFields
import com.github.damontecres.wholphin.ui.components.VoiceInputManager
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.toBaseItems
import com.github.damontecres.wholphin.util.ApiRequestPager
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import timber.log.Timber
import java.util.UUID

@HiltViewModel(assistedFactory = SearchForViewModel.Factory::class)
class SearchForViewModel
    @AssistedInject
    constructor(
        private val api: ApiClient,
        private val serverRepository: ServerRepository,
        val navigationManager: NavigationManager,
        val voiceInputManager: VoiceInputManager,
        private val lookups: SearchLookupService,
        @Assisted val searchType: BaseItemKind,
    ) : ViewModel() {
        @AssistedFactory
        interface Factory {
            fun create(searchType: BaseItemKind): SearchForViewModel
        }

        private var profile = if (PerfFeatures.search) serverRepository.searchProfile() else null
        val state = MutableStateFlow(SearchForState(epoch = profile?.epoch))
        private var requestJob: Job? = null

        init {
            if (PerfFeatures.search) {
                viewModelScope.launch {
                    serverRepository.sessionEpoch.collectLatest {
                        val owner = serverRepository.searchProfile()
                        if (profile != owner) {
                            requestJob?.cancel()
                            profile = owner
                            state.value = SearchForState(epoch = owner?.epoch)
                        }
                        if (owner != null) recent(owner)
                    }
                }
            } else {
                viewModelScope.launchIO { recent(null) }
            }
        }

        private suspend fun recent(owner: SearchProfile?) {
            try {
                val request =
                    GetItemsRequest(
                        userId = owner?.userId ?: serverRepository.currentUser?.id,
                        includeItemTypes = listOf(searchType),
                        recursive = true,
                        fields = SlimItemFields,
                        sortBy = listOf(ItemSortBy.DATE_LAST_CONTENT_ADDED),
                        sortOrder = listOf(SortOrder.DESCENDING),
                        limit = 25,
                    )
                val recent =
                    if (owner == null) {
                        api.itemsApi.getItems(request).toBaseItems(api, false)
                    } else {
                        lookups
                            .items(owner, request.copy(enableTotalRecordCount = false))
                            .items
                            .filter { it.type == searchType }
                            .distinctBy { it.id }
                    }
                if (owner != null && !owner.current(serverRepository)) return
                state.update {
                    it.copy(recent = SearchResult.Success(recent))
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                if (owner != null && !owner.current(serverRepository)) return
                Timber.e(ex, "Error fetching recent %s", searchType)
                state.update {
                    it.copy(recent = SearchResult.Error(ex))
                }
            }
        }

        fun editing(pending: Boolean = false) {
            PerfTrace.stage("search_for_input")
            requestJob?.cancel()
            // Invalidate stale actions immediately. Repeated edits share one pending state so
            // Settings doesn't rebuild Suggestions or flash "No results" on every keystroke.
            state.update { it.copy(query = "", results = if (pending) SearchResult.Searching else SearchResult.NoQuery) }
        }

        /** The field owns this delay and cancels it on another keystroke, submit or dismissal. */
        internal fun typed(
            scope: CoroutineScope,
            query: String,
            legacyDelayMs: Long = searchDelayMs(query),
        ): Job? {
            val owner = profile
            if (PerfFeatures.search) {
                editing(pending = query.isNotBlank())
                if (query.isBlank()) return null
            }
            return scope.launch {
                delay(if (PerfFeatures.search) searchDelayMs(query) else legacyDelayMs)
                if (owner == profile) search(searchType, query)
            }
        }

        fun search(
            searchType: BaseItemKind,
            query: String,
        ) {
            if (PerfFeatures.search) {
                if (searchType == this.searchType) searchCurrent(query)
                return
            }
            if (state.value.query == query && state.value.results is SearchResult.Success) return
            requestJob?.cancel()
            val trace = PerfTrace.token()
            requestJob =
                viewModelScope.launchIO {
                    ensureActive()
                    if (query.isNotBlank() || state.value.query.isNotBlank()) {
                        if (query.isBlank()) {
                            state.update { it.copy(query = query, results = SearchResult.NoQuery) }
                            return@launchIO
                        }
                        state.update { it.copy(query = query, results = SearchResult.NoQuery) }
                        try {
                            val request =
                                GetItemsRequest(
                                    userId = serverRepository.currentUser?.id,
                                    searchTerm = query,
                                    includeItemTypes = listOf(searchType),
                                    recursive = true,
                                    fields = SlimItemFields,
                                )
                            PerfTrace.stage("search_server_start", trace)
                            val pager = ApiRequestPager(api, request, GetItemsRequestHandler, viewModelScope).init()
                            PerfTrace.stage("search_server_ready", trace)
                            ensureActive()
                            state.update {
                                if (it.query != query) return@update it
                                it.copy(
                                    query = query,
                                    results = SearchResult.Success(pager),
                                )
                            }
                            if (pager.isNotEmpty() && pager[0] != null) PerfTrace.stage("search_for_result", trace)
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            ensureActive()
                            Timber.e(ex)
                            state.update { it.copy(query = query, results = SearchResult.Error(ex)) }
                        }
                    }
                }
        }

        private fun searchCurrent(query: String) {
            val owner = profile ?: return
            if (!owner.current(serverRepository)) return
            val previous = state.value
            if (previous.query == query && (requestJob?.isActive == true || previous.results is SearchResult.Success)) return
            requestJob?.cancel()
            if (query.isBlank()) {
                state.update { it.copy(query = "", results = SearchResult.NoQuery) }
                return
            }
            val trace = PerfTrace.token()
            PerfTrace.stage("search_for_start", trace)
            state.update { it.copy(query = query, results = SearchResult.Searching) }
            requestJob =
                viewModelScope.launch {
                    val request =
                        GetItemsRequest(
                            userId = owner.userId,
                            searchTerm = query,
                            includeItemTypes = listOf(searchType),
                            recursive = true,
                            fields = SlimItemFields,
                            limit = DEFAULT_PAGE_SIZE,
                        )
                    // Settings iterates the whole list. Never hand it a lazy pager whose missing items
                    // launch jobs in the view model scope long after the query has been superseded.
                    val found = linkedMapOf<UUID, BaseItem>()
                    var offset = 0
                    var total = 0
                    try {
                        do {
                            val page = lookups.items(owner, request.copy(startIndex = offset, enableTotalRecordCount = offset == 0))
                            ensureActive()
                            if (!owner.current(serverRepository) || state.value.query != query) return@launch
                            if (offset == 0) total = page.serverTotal
                            val before = found.size
                            page.items.forEach { if (it.type == searchType) found[it.id] = it }
                            // Advance by the server's page, even if the profile guard removed every item.
                            offset += DEFAULT_PAGE_SIZE
                            // Settings consumes every item. Publish the first usable page and the
                            // complete answer, without rebuilding the preference screen for each page.
                            if ((before == 0 && found.isNotEmpty()) || offset >= total) {
                                state.update { it.copy(results = SearchResult.Success(found.values.toList())) }
                                if (before == 0) PerfTrace.stage(if (found.isEmpty()) "search_for_empty" else "search_for_result", trace)
                            }
                        } while (offset < total)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        ensureActive()
                        if (owner.current(serverRepository) && state.value.query == query && found.isEmpty()) {
                            state.update { it.copy(results = SearchResult.Error(ex)) }
                        }
                    }
                }
        }
    }

data class SearchForState(
    val epoch: Long? = null,
    val query: String = "",
    val recent: SearchResult = SearchResult.Searching,
    val results: SearchResult = SearchResult.NoQuery,
)
