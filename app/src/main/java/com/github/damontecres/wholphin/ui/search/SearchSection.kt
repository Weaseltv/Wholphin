package com.github.damontecres.wholphin.ui.search

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.services.SearchIndexService
import com.github.damontecres.wholphin.services.SearchLookupService
import com.github.damontecres.wholphin.services.SearchProfile
import com.github.damontecres.wholphin.ui.SlimItemFields
import com.github.damontecres.wholphin.util.FuzzySearch
import com.github.damontecres.wholphin.util.SearchRelevance
import com.github.damontecres.wholphin.util.WholphinDispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.jellyfin.sdk.model.api.request.GetPersonsRequest
import java.util.UUID

/** Local names only. Nothing in this snapshot authorizes a card, even on a repeat search. */
internal class SearchRanking(
    private val index: SearchIndexService.Index,
    private val query: String,
    private val types: List<BaseItemKind>,
    private val ranked: FuzzySearch.Ranked<FuzzySearch.Entry>,
) {
    // Ranking caps are per type, so filtering the same stable ordering also gives each separate row.
    fun forSection(
        active: SearchIndexService.Index?,
        text: String,
        requested: List<BaseItemKind>,
    ): FuzzySearch.Ranked<FuzzySearch.Entry>? =
        when {
            active !== index || text != query || requested.isEmpty() || !types.containsAll(requested) -> null
            requested == types -> ranked
            else -> ranked.mapNotNull { entry -> entry.takeIf { it.type in requested } }
        }
}

internal suspend fun rankTitles(
    titles: SearchIndexService.Index,
    types: List<BaseItemKind>,
    query: String,
    trace: Long?,
): FuzzySearch.Ranked<FuzzySearch.Entry>? =
    try {
        withContext(WholphinDispatchers.Default) {
            PerfTrace.stage("search_rank_start", trace)
            FuzzySearch
                .rank(titles.entriesFor(types), query) { ensureActive() }
                .also { PerfTrace.stage("search_rank_ready", trace) }
        }
    } catch (ex: CancellationException) {
        throw ex
    } catch (_: Exception) {
        PerfTrace.stage("search_rank_failed", trace)
        null
    }

/** One row or the combined grid. Only the caller's dispatcher merges results, never the lookup workers. */
internal class SearchSection(
    private val profile: SearchProfile,
    private val query: String,
    private val types: List<BaseItemKind>,
    private val combined: Boolean,
    private val lookups: SearchLookupService,
    private val index: StateFlow<SearchIndexService.Index?>,
    private val publish: (SearchResult) -> Unit,
) {
    private val trace = PerfTrace.token()

    // Movie and series searches display primary posters and rank by name. Use the same
    // fields for the ID and term reads so the second reply needn't replace identical cards.
    private val posterOnly =
        PerfFeatures.search &&
            when (types.singleOrNull()) {
                BaseItemKind.MOVIE, BaseItemKind.SERIES -> true
                else -> false
            }
    private val fields = if (posterOnly) SlimItemFields - ItemFields.SORT_NAME else SlimItemFields
    private val images = if (posterOnly) listOf(ImageType.PRIMARY) else null
    private val imageLimit = if (posterOnly) 1 else null
    private val indexedTypes = types.filter { it in FuzzySearch.TYPES }
    private var ranked = FuzzySearch.Ranked<FuzzySearch.Entry>(emptyList(), emptyList())
    private val verified = mutableMapOf<UUID, BaseItem>()
    private var server: List<BaseItem>? = null
    private var error: SearchResult.Error? = null
    private var pending = 0
    private var awaitingIndex = false

    suspend fun run(prepared: SearchRanking? = null) =
        coroutineScope {
            if (types.isEmpty()) {
                // An empty includeItemTypes would search every type.
                publish(SearchResult.Success(emptyList()))
                return@coroutineScope
            }
            val ready = index.value?.takeIf { indexedTypes.isNotEmpty() && it.holds(profile.serverId, profile.userId, indexedTypes) }
            awaitingIndex = ready == null && indexedTypes.isNotEmpty()
            val early = prepared?.forSection(ready, query, indexedTypes)
            if (early != null) {
                // Queue the member's ID checks before broad term searches occupy the connections.
                // Never wait for them. The server can find other fields or beat a slow ID check.
                ranked = early
                verifyMissing()
            } else if (ready != null) {
                pending = 1
            }
            launch {
                try {
                    server = searchServer()
                    server?.forEach { verified[it.id] = it }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    error = SearchResult.Error(ex)
                }
                ensureActive()
                emit()
            }
            if (early != null || indexedTypes.isEmpty()) return@coroutineScope

            // A cold index can arrive long after the server has answered. Even an empty server result
            // is useful in that case. This observer belongs to this edit and dies with it.
            if (ready == null) PerfTrace.stage("search_index_wait", trace)
            val titles = ready ?: index.first { it?.holds(profile.serverId, profile.userId, indexedTypes) == true }!!
            awaitingIndex = false
            PerfTrace.stage("search_index_ready", trace)
            pending = 1
            val matches = rankTitles(titles, indexedTypes, query, trace)
            if (matches == null) {
                pending = 0
                emit()
                return@coroutineScope
            }
            ranked = matches
            verifyMissing()
        }

    private fun CoroutineScope.verifyMissing() {
        // A server match already carries the filtered fields. Only request the missing IDs.
        val missing = ranked.all.filterNot { it.id in verified }.groupBy { it.type }
        pending = missing.size
        emit()
        missing.forEach { (kind, entries) ->
            launch {
                val ids = entries.map { it.id }.distinct()
                try {
                    val page =
                        lookups.items(
                            profile,
                            GetItemsRequest(
                                userId = profile.userId,
                                ids = ids,
                                fields = fields,
                                enableImageTypes = images,
                                imageTypeLimit = imageLimit,
                                enableTotalRecordCount = false,
                            ),
                        )
                    ensureActive()
                    page.items.forEach { if (it.type == kind && it.id in ids) verified[it.id] = it }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (_: Exception) {
                    // One unavailable type mustn't suppress the others or overwrite a server match.
                    PerfTrace.stage("search_ids_failed", trace)
                }
                ensureActive()
                pending--
                emit()
            }
        }
    }

    private fun emit() {
        // A saved name alone is never a result. Even the first partial list uses freshly checked DTOs.
        val permitted =
            ranked.mapNotNull { entry ->
                // A stale index may still have a former title for a renamed item.
                verified[entry.id]?.takeIf { it.type == entry.type && it.name == entry.name }
            }
        val merged = FuzzySearch.merge(permitted, server.orEmpty()) { it.id }
        when {
            merged.isNotEmpty() -> publish(SearchResult.Success(merged))
            pending != 0 -> return
            server != null -> publish(SearchResult.Success(emptyList(), awaitingIndex))
            else -> error?.let(publish)
        }
    }

    private suspend fun searchServer(): List<BaseItem> {
        val page =
            if (!combined && types.single() == BaseItemKind.PERSON) {
                lookups.persons(
                    profile,
                    GetPersonsRequest(userId = profile.userId, searchTerm = query, fields = SlimItemFields, limit = SEARCH_LIMIT),
                )
            } else {
                lookups.items(
                    profile,
                    GetItemsRequest(
                        userId = profile.userId,
                        searchTerm = query,
                        recursive = true,
                        includeItemTypes = types,
                        fields = fields,
                        enableImageTypes = images,
                        imageTypeLimit = imageLimit,
                        limit = SEARCH_LIMIT,
                        enableTotalRecordCount = false,
                    ),
                )
            }
        return withContext(WholphinDispatchers.Default) {
            // Compute the score once per item, especially for non-literal matches.
            page.items
                .filter { it.type in types }
                .distinctBy { it.id }
                .map {
                    ensureActive()
                    it to SearchRelevance.score(it, query)
                }.sortedBy { it.second }
                .map { it.first }
        }
    }
}
