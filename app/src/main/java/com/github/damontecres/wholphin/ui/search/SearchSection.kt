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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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

internal const val PHASE1_PER_TYPE_LIMIT = 8
internal const val PHASE1_TOTAL_LIMIT = 12
internal const val PHASE2_GUARD_TIMEOUT_MS = 750L
internal const val PHASE2_POST_HIT_YIELD_MS = 25L

/** Search cards never render item overview text, so omit OVERVIEW from every search payload. */
internal val SearchItemFields = SlimItemFields - ItemFields.OVERVIEW

/** Movie, series and collection cards only need primary artwork and never sort by sortName. */
internal val SearchPosterFields = SearchItemFields - ItemFields.SORT_NAME
internal val SearchPosterImageTypes = listOf(ImageType.PRIMARY)

/**
 * Selects the Phase-1 coalesced ID batch from [ranked]: up to [PHASE1_PER_TYPE_LIMIT] IDs per matched type,
 * capped at [PHASE1_TOTAL_LIMIT] total, round-robined by rank index so every matched type gets its top hits first.
 */
internal fun selectPhase1Ids(ranked: FuzzySearch.Ranked<FuzzySearch.Entry>): List<UUID> {
    val all = ranked.all
    if (all.isEmpty()) return emptyList()
    val byType =
        all
            .groupBy { it.type }
            .mapValues { (_, entries) -> entries.map { it.id }.distinct().take(PHASE1_PER_TYPE_LIMIT) }
    val selected = LinkedHashSet<UUID>(minOf(PHASE1_TOTAL_LIMIT, all.size))
    var index = 0
    while (selected.size < PHASE1_TOTAL_LIMIT) {
        var added = false
        for (ids in byType.values) {
            if (index < ids.size && selected.size < PHASE1_TOTAL_LIMIT) {
                selected.add(ids[index])
                added = true
            }
        }
        if (!added) break
        index++
    }
    return selected.toList()
}

/** Local names only. Nothing in this snapshot authorizes a card, even on a repeat search. */
internal class SearchRanking(
    private val index: SearchIndexService.Index,
    private val query: String,
    private val types: List<BaseItemKind>,
    val ranked: FuzzySearch.Ranked<FuzzySearch.Entry>,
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

/**
 * Coordinates two-phase ID-first search across all active sections of one edit:
 * - Phase 1 coalesces the top ranked candidate IDs across matched indexed types into ONE single by-ID
 *   `GetItemsRequest` with zero competing term scans.
 * - Phase 2 unlocks broad term scans and tail ID checks as soon as Phase 1 returns (or after
 *   [PHASE2_GUARD_TIMEOUT_MS] if the ID call is slow), and immediately at t=0 when the index is cold or has 0 hits.
 */
internal class SearchPhaseCoordinator(
    private val profile: SearchProfile,
    private val query: String,
    private val indexedTypes: List<BaseItemKind>,
    private val readyIndex: SearchIndexService.Index?,
    private val prepared: SearchRanking?,
    private val rankIfUnprepared: Boolean,
    private val lookups: SearchLookupService,
) {
    private val rankingReady = CompletableDeferred<SearchRanking?>()
    private val phase1Done = CompletableDeferred<Pair<Set<UUID>, Map<UUID, BaseItem>>>()
    private val phase2Gate = CompletableDeferred<Unit>()

    fun start(scope: CoroutineScope): Job {
        val trace = PerfTrace.token()
        return scope.launch {
            var guard: Job? = null
            try {
                val ranking =
                    when {
                        prepared != null -> {
                            prepared
                        }

                        rankIfUnprepared && readyIndex != null && indexedTypes.isNotEmpty() -> {
                            guard =
                                launch {
                                    delay(PHASE2_GUARD_TIMEOUT_MS)
                                    phase2Gate.complete(Unit)
                                }
                            rankTitles(readyIndex, indexedTypes, query, trace)?.let {
                                SearchRanking(readyIndex, query, indexedTypes, it)
                            }
                        }

                        else -> {
                            null
                        }
                    }
                rankingReady.complete(ranking)
                val ids = ranking?.let { selectPhase1Ids(it.ranked) }.orEmpty()
                val idSet = ids.toSet()
                if (ids.isEmpty()) {
                    phase1Done.complete(emptySet<UUID>() to emptyMap())
                    phase2Gate.complete(Unit)
                    return@launch
                }
                if (guard == null) {
                    guard =
                        launch {
                            delay(PHASE2_GUARD_TIMEOUT_MS)
                            phase2Gate.complete(Unit)
                        }
                }
                try {
                    val page =
                        lookups.items(
                            profile,
                            GetItemsRequest(
                                userId = profile.userId,
                                ids = ids,
                                fields = SearchPosterFields,
                                enableImageTypes = SearchPosterImageTypes,
                                imageTypeLimit = 1,
                                enableTotalRecordCount = false,
                            ),
                        )
                    ensureActive()
                    val verified = page.items.filter { it.id in idSet }.associateBy { it.id }
                    phase1Done.complete(idSet to verified)
                    // Let the main thread bind, lay out, and focus verified Phase-1 cards before waking
                    // Phase-2 broad term scans so RecyclerView painting is not delayed by coroutine dispatch.
                    if (verified.isNotEmpty() && !phase2Gate.isCompleted) {
                        delay(PHASE2_POST_HIT_YIELD_MS)
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (_: Exception) {
                    PerfTrace.stage("search_ids_failed", trace)
                    // Nothing was checked: each section asks for its own titles again
                    phase1Done.complete(emptySet<UUID>() to emptyMap())
                }
            } catch (ex: CancellationException) {
                rankingReady.cancel(ex)
                phase1Done.cancel(ex)
                phase2Gate.cancel(ex)
                throw ex
            } finally {
                guard?.cancel()
                phase2Gate.complete(Unit)
            }
        }
    }

    suspend fun awaitRanking(): SearchRanking? = rankingReady.await()

    suspend fun awaitPhase1(): Pair<Set<UUID>, Map<UUID, BaseItem>> = phase1Done.await()

    suspend fun awaitPhase2Gate() = phase2Gate.await()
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

    // Movie, series and collection searches display primary posters and rank by name. Use the same
    // fields for the ID and term reads so the second reply needn't replace identical cards.
    private val posterOnly =
        PerfFeatures.search &&
            when (types.singleOrNull()) {
                BaseItemKind.MOVIE, BaseItemKind.SERIES, BaseItemKind.BOX_SET -> true
                else -> false
            }
    private val fields =
        when {
            !PerfFeatures.search -> SlimItemFields
            posterOnly -> SearchPosterFields
            else -> SearchItemFields
        }
    private val byIdFields = if (PerfFeatures.search) SearchPosterFields else SlimItemFields
    private val byIdImages = if (PerfFeatures.search) SearchPosterImageTypes else null
    private val byIdImageLimit = if (PerfFeatures.search) 1 else null
    private val images = if (posterOnly) SearchPosterImageTypes else null
    private val imageLimit = if (posterOnly) 1 else null
    private val indexedTypes = types.filter { it in FuzzySearch.TYPES }
    private var ranked = FuzzySearch.Ranked<FuzzySearch.Entry>(emptyList(), emptyList())
    private val verified = mutableMapOf<UUID, BaseItem>()
    private var server: List<BaseItem>? = null
    private var error: SearchResult.Error? = null
    private var lookupFailed = false
    private var pending = 0
    private var awaitingIndex = false

    suspend fun run(
        prepared: SearchRanking? = null,
        coordinator: SearchPhaseCoordinator? = null,
    ) = coroutineScope {
        if (types.isEmpty()) {
            // An empty includeItemTypes would search every type.
            publish(SearchResult.Success(emptyList()))
            return@coroutineScope
        }
        val ready = index.value?.takeIf { indexedTypes.isNotEmpty() && it.holds(profile.serverId, profile.userId, indexedTypes) }
        awaitingIndex = ready == null && indexedTypes.isNotEmpty()

        if (coordinator != null) {
            if (indexedTypes.isEmpty()) {
                coordinator.awaitPhase2Gate()
                ensureActive()
                runServerSearch()
                return@coroutineScope
            }
            if (ready != null) pending = 1
            launch {
                coordinator.awaitPhase2Gate()
                ensureActive()
                runServerSearch()
            }
            val sharedRanking = coordinator.awaitRanking()
            val early = (prepared ?: sharedRanking)?.forSection(ready, query, indexedTypes)
            if (early != null) {
                ranked = early
                if (early.all.isNotEmpty()) {
                    pending = 1
                    val (checkedIds, phase1Verified) = coordinator.awaitPhase1()
                    ensureActive()
                    for (entry in ranked.all) {
                        val item = phase1Verified[entry.id]
                        if (item != null && item.type == entry.type) verified[item.id] = item
                    }
                    verifyMissing(alreadyChecked = checkedIds)
                } else {
                    pending = 0
                    emit()
                }
                return@coroutineScope
            }
            awaitColdIndexAndVerify(ready)
            return@coroutineScope
        }

        val early = prepared?.forSection(ready, query, indexedTypes)
        if (early != null) {
            ranked = early
            runLocalTwoPhase()
            return@coroutineScope
        }
        if (ready != null && PerfFeatures.search) {
            pending = 1
            val matches = rankTitles(ready, indexedTypes, query, trace)
            if (matches == null) {
                pending = 0
                launch { runServerSearch() }
                return@coroutineScope
            }
            ranked = matches
            runLocalTwoPhase()
            return@coroutineScope
        }
        if (ready != null) pending = 1
        launch { runServerSearch() }
        if (indexedTypes.isEmpty()) return@coroutineScope
        awaitColdIndexAndVerify(ready)
    }

    private fun CoroutineScope.runLocalTwoPhase() {
        val phase1Ids = if (PerfFeatures.search) selectPhase1Ids(ranked) else emptyList()
        if (phase1Ids.isEmpty()) {
            pending = 0
            launch { runServerSearch() }
            return
        }
        val phase1Set = phase1Ids.toSet()
        val phase2Gate = CompletableDeferred<Unit>()
        val guard =
            launch {
                delay(PHASE2_GUARD_TIMEOUT_MS)
                phase2Gate.complete(Unit)
            }
        pending = 1
        launch {
            var checked = emptySet<UUID>()
            try {
                val page =
                    lookups.items(
                        profile,
                        GetItemsRequest(
                            userId = profile.userId,
                            ids = phase1Ids,
                            fields = byIdFields,
                            enableImageTypes = byIdImages,
                            imageTypeLimit = byIdImageLimit,
                            enableTotalRecordCount = false,
                        ),
                    )
                ensureActive()
                page.items.forEach { if (it.type in indexedTypes && it.id in phase1Set) verified[it.id] = it }
                checked = phase1Set
            } catch (ex: CancellationException) {
                throw ex
            } catch (_: Exception) {
                PerfTrace.stage("search_ids_failed", trace)
            } finally {
                guard.cancel()
                phase2Gate.complete(Unit)
            }
            ensureActive()
            // After a failure nothing was checked: ask again, one request per type
            verifyMissing(alreadyChecked = checked)
        }
        launch {
            phase2Gate.await()
            ensureActive()
            runServerSearch()
        }
    }

    private suspend fun CoroutineScope.awaitColdIndexAndVerify(ready: SearchIndexService.Index?) {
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
            return
        }
        ranked = matches
        verifyMissing()
    }

    private suspend fun runServerSearch() {
        try {
            server = searchServer()
            server?.forEach { verified[it.id] = it }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            error = SearchResult.Error(ex)
        }
        currentCoroutineContext().ensureActive()
        emit()
    }

    private fun CoroutineScope.verifyMissing(alreadyChecked: Set<UUID> = emptySet()) {
        // A server match or Phase-1 batch already checked these IDs. Only request the missing IDs.
        val missing = ranked.all.filterNot { it.id in verified || it.id in alreadyChecked }.groupBy { it.type }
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
                                fields = byIdFields,
                                enableImageTypes = byIdImages,
                                imageTypeLimit = byIdImageLimit,
                                enableTotalRecordCount = false,
                            ),
                        )
                    ensureActive()
                    page.items.forEach { if (it.type == kind && it.id in ids) verified[it.id] = it }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (_: Exception) {
                    // One unavailable type mustn't suppress the others or overwrite a server match.
                    lookupFailed = true
                    PerfTrace.stage("search_ids_failed", trace)
                }
                ensureActive()
                pending--
                emit()
            }
        }
    }

    private fun emit() {
        // A saved name alone is never a result. Even the first partial list uses freshly checked DTOs, so an item
        // renamed since the index was saved is found by its former title and shows the new one.
        val permitted =
            ranked.mapNotNull { entry ->
                verified[entry.id]?.takeIf { it.type == entry.type }
            }
        val merged = FuzzySearch.merge(permitted, server.orEmpty()) { it.id }
        when {
            merged.isNotEmpty() -> publish(SearchResult.Success(merged, incomplete = error != null || lookupFailed))
            pending != 0 -> return
            server != null -> publish(SearchResult.Success(emptyList(), awaitingIndex, incomplete = lookupFailed))
            else -> error?.let(publish)
        }
    }

    private suspend fun searchServer(): List<BaseItem> {
        val page =
            if (!combined && types.single() == BaseItemKind.PERSON) {
                lookups.persons(
                    profile,
                    GetPersonsRequest(
                        userId = profile.userId,
                        searchTerm = query,
                        fields = if (PerfFeatures.search) SearchItemFields else SlimItemFields,
                        limit = SEARCH_LIMIT,
                    ),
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
