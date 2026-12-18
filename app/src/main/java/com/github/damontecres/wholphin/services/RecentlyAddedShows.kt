package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.HomeRowConfig
import com.github.damontecres.wholphin.data.model.RecentlyAddedExtras
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import com.github.damontecres.wholphin.util.RequestPager
import com.github.damontecres.wholphin.util.WholphinDispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import timber.log.Timber
import java.time.LocalDateTime
import java.util.UUID
import javax.inject.Inject
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration

/**
 * Recently Added TV Shows (owner 2026-12-08). Jellyfin's grouped latest endpoint gives each show one card: an Episode
 * (one new episode), a Season (several, all in one season) or a Series (several seasons, or a show with only one).
 * It sends neither how many episodes a card stands for nor, on a Season or Episode, the show's overview, so this loads
 * them after the row ([request]) and Home puts them on the row's cards ([withExtras]):
 *
 * - A Season or Series card's latest batch: its episodes newest first, counted down to the first one added more than
 *   [BATCH_WINDOW] before the newest. Jellyfin's date filters can't do it (MinDateCreated is ignored, and
 *   MinDateLastSaved moves with every metadata refresh), so the episodes are paged through [PAGE_SIZE] at a time and
 *   the paging stops at that first older one.
 * - The show's overview, for a Season or Episode card without one of its own: one request for all such shows.
 *
 * One per Home screen, and one per its "View more" page (not a singleton): overviews are kept per show for the
 * screen's life, and counts per card. The page counts only the cards it shows ([requestCards]), as it can list
 * hundreds. As Home stays alive while the app runs, a count is taken again on a Home update once it's
 * [COUNT_FRESH_FOR] old (a season can get more episodes under the same card), the old one shown until then. A card is
 * never asked for twice while it's in flight; one that failed is asked again on a later update, at most once per
 * [RETRY_AFTER].
 */
class RecentlyAddedShows
    @Inject
    constructor(
        private val api: ApiClient,
    ) {
        /** What has loaded: latest batch counts by card id, overviews by show id ("" for a show without one) */
        data class Loaded(
            val counts: Map<UUID, Int> = emptyMap(),
            val overviews: Map<UUID, String> = emptyMap(),
        ) {
            fun isEmpty(): Boolean = counts.isEmpty() && overviews.isEmpty()
        }

        private val _loaded = MutableStateFlow(Loaded())
        val loaded: StateFlow<Loaded> = _loaded

        private val lock = Any()

        /** The profile the loaded extras are for; another one starts them over */
        private var userId: UUID? = null

        /** Cards being counted and shows whose overview is being fetched */
        private val inFlight = HashSet<UUID>()

        /** When a card's count or a show's overview last failed */
        private val failedAt = HashMap<UUID, Long>()

        /** When each card's count was taken */
        private val countedAt = HashMap<UUID, Long>()

        private val counting = Semaphore(MAX_PARALLEL)

        private val deferred = MutableStateFlow(false)
        private var initialDelayUserId: UUID? = null
        private var initialWake: CompletableDeferred<Unit>? = null

        /** Exposed for tests */
        internal var clock: () -> Long = System::currentTimeMillis

        /** Exposed for tests */
        internal var initialCountDelayMs: Long = INITIAL_COUNT_DELAY_MS

        /**
         * Pause or resume background episode-count fanout (e.g. while Home's critical rows are refreshing).
         * Calling `setDeferLoading(false)` also wakes any pending cold-start deferral immediately.
         */
        fun setDeferLoading(defer: Boolean) {
            deferred.value = defer
            if (!defer) {
                synchronized(lock) { initialWake?.complete(Unit) }
            }
        }

        /**
         * Loads, in [scope], what [rows]' Recently Added TV Shows cards are missing for [userId]: a Season or Series
         * card's count, and the show's overview for a Season or Episode card with none of its own.
         */
        fun request(
            scope: CoroutineScope,
            userId: UUID?,
            rows: List<HomeRowLoadingState>,
        ) = requestCards(scope, userId, rows.flatMap(::showCards), withOverviews = true, deferInitial = true)

        /**
         * Loads, in [scope], what the Recently Added TV Shows [cards] are missing for [userId]: a Season or Series card's
         * count and, [withOverviews], the show's overview for a Season or Episode card with none of its own. Its "View
         * more" page asks for the cards it shows as they come on screen, without overviews (it has no banner).
         */
        fun requestCards(
            scope: CoroutineScope,
            userId: UUID?,
            cards: List<BaseItem>,
            withOverviews: Boolean = true,
        ) = requestCards(scope, userId, cards, withOverviews, deferInitial = false)

        private fun requestCards(
            scope: CoroutineScope,
            userId: UUID?,
            cards: List<BaseItem>,
            withOverviews: Boolean,
            deferInitial: Boolean,
        ) {
            if (userId == null || cards.isEmpty()) return
            var startWindowWake: CompletableDeferred<Unit>? = null
            val (toCount, toDescribe, delayWake) =
                synchronized(lock) {
                    if (this.userId != userId) {
                        this.userId = userId
                        inFlight.clear()
                        failedAt.clear()
                        countedAt.clear()
                        _loaded.value = Loaded()
                        initialDelayUserId = null
                        initialWake?.complete(Unit)
                        initialWake = null
                    }
                    val wake =
                        if (deferInitial && initialCountDelayMs > 0L) {
                            if (initialDelayUserId != userId) {
                                initialDelayUserId = userId
                                CompletableDeferred<Unit>().also {
                                    initialWake = it
                                    startWindowWake = it
                                }
                            } else {
                                initialWake?.takeIf { !it.isCompleted }
                            }
                        } else {
                            null
                        }
                    val loaded = _loaded.value
                    val now = clock()
                    val wanted = { id: UUID -> id !in inFlight && failedAt[id]?.let { now - it < RETRY_AFTER.inWholeMilliseconds } != true }
                    val toCount =
                        cards
                            .filter { it.type == BaseItemKind.SEASON || it.type == BaseItemKind.SERIES }
                            .map { it.id }
                            .distinct()
                            .filter { id -> countedAt[id]?.let { now - it < COUNT_FRESH_FOR.inWholeMilliseconds } != true && wanted(id) }
                    val toDescribe =
                        cards
                            .filter {
                                withOverviews &&
                                    (it.type == BaseItemKind.SEASON || it.type == BaseItemKind.EPISODE) &&
                                    it.data.overview.isNullOrBlank()
                            }.mapNotNull { it.data.seriesId }
                            .distinct()
                            .filter { it !in loaded.overviews && wanted(it) }
                    inFlight += toCount
                    inFlight += toDescribe
                    Triple(toCount, toDescribe, wake)
                }
            startWindowWake?.let { wake ->
                scope.launch(WholphinDispatchers.IO) {
                    delay(initialCountDelayMs)
                    wake.complete(Unit)
                }
            }
            // The overviews first: the banner shows the focused card's as soon as it's in
            if (toDescribe.isNotEmpty()) {
                scope.launch(WholphinDispatchers.IO) {
                    describe(userId, toDescribe, delayWake)
                }
            }
            toCount.forEach { id ->
                scope.launch(WholphinDispatchers.IO) {
                    count(userId, id, delayWake)
                }
            }
        }

        private suspend fun awaitBeforeFetch(
            delayMs: Long,
            wake: CompletableDeferred<Unit>?,
        ) {
            if (deferred.value) {
                withTimeoutOrNull(MAX_DEFER_MS) { deferred.first { !it } }
            }
            if (wake != null && delayMs > 0L && !wake.isCompleted) {
                withTimeoutOrNull(delayMs) { wake.await() }
            }
            if (deferred.value) {
                withTimeoutOrNull(MAX_DEFER_MS) { deferred.first { !it } }
            }
        }

        private suspend fun count(
            userId: UUID,
            cardId: UUID,
            wake: CompletableDeferred<Unit>?,
        ) {
            var count: Int? = null
            var cancelled = false
            try {
                awaitBeforeFetch(initialCountDelayMs, wake)
                if (synchronized(lock) { this.userId != userId }) return
                count = counting.withPermit { latestBatch(userId, cardId) }
            } catch (ex: CancellationException) {
                cancelled = true
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Recently added: couldn't count %s", cardId)
            } finally {
                val counted = count
                synchronized(lock) {
                    if (this.userId == userId) {
                        inFlight -= cardId
                        if (counted != null) {
                            countedAt[cardId] = clock()
                            _loaded.update { it.copy(counts = it.counts + (cardId to counted)) }
                        } else if (!cancelled) {
                            // A count taken earlier stays until a new one is had
                            failedAt[cardId] = clock()
                        }
                    }
                }
            }
        }

        /**
         * How many of [parentId]'s episodes (a season's or a show's) came in its latest batch: newest first, down to the
         * first one added more than [BATCH_WINDOW] before the newest. 0 when it has none.
         */
        internal suspend fun latestBatch(
            userId: UUID,
            parentId: UUID,
        ): Int {
            var cutoff: LocalDateTime? = null
            var count = 0
            var start = 0
            repeat(MAX_PAGES) {
                val page =
                    api.itemsApi
                        .getItems(
                            GetItemsRequest(
                                userId = userId,
                                parentId = parentId,
                                recursive = true,
                                includeItemTypes = listOf(BaseItemKind.EPISODE),
                                isMissing = false,
                                fields = listOf(ItemFields.DATE_CREATED),
                                sortBy = listOf(ItemSortBy.DATE_CREATED),
                                sortOrder = listOf(SortOrder.DESCENDING),
                                startIndex = start,
                                limit = PAGE_SIZE,
                                enableImages = false,
                                enableUserData = false,
                                enableTotalRecordCount = false,
                            ),
                        ).content.items
                for (episode in page) {
                    val created = episode.dateCreated ?: continue
                    val oldest = cutoff ?: created.minus(BATCH_WINDOW.toJavaDuration()).also { cutoff = it }
                    if (created < oldest) return count
                    count++
                }
                if (page.size < PAGE_SIZE) return count
                start += page.size
            }
            Timber.w("Recently added: %s has more than %s episodes in its latest batch", parentId, count)
            return count
        }

        /** The overviews of the shows [seriesIds], in one request */
        private suspend fun describe(
            userId: UUID,
            seriesIds: List<UUID>,
            wake: CompletableDeferred<Unit>?,
        ) {
            var found: Map<UUID, String>? = null
            var cancelled = false
            try {
                awaitBeforeFetch(INITIAL_OVERVIEW_DELAY_MS, wake)
                if (synchronized(lock) { this.userId != userId }) return
                found =
                    api.itemsApi
                        .getItems(
                            GetItemsRequest(
                                userId = userId,
                                ids = seriesIds,
                                fields = listOf(ItemFields.OVERVIEW),
                                enableImages = false,
                                enableUserData = false,
                                enableTotalRecordCount = false,
                            ),
                        ).content.items
                        .associate { it.id to it.overview.orEmpty() }
            } catch (ex: CancellationException) {
                cancelled = true
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Recently added: couldn't get the overviews of %s shows", seriesIds.size)
            } finally {
                val overviews = found
                synchronized(lock) {
                    if (this.userId == userId) {
                        inFlight -= seriesIds.toSet()
                        if (overviews != null) {
                            // A show the server didn't return has none to give: not asked again
                            _loaded.update { it.copy(overviews = it.overviews + seriesIds.associateWith { id -> overviews[id].orEmpty() }) }
                        } else if (!cancelled) {
                            seriesIds.forEach { failedAt[it] = clock() }
                        }
                    }
                }
            }
        }

        /** The last rows given to [withExtras], by index: what came in, with what was loaded then, and what went out */
        private val shown = HashMap<Int, Triple<HomeRowLoadingState.Success, Loaded, HomeRowLoadingState.Success>>()

        /**
         * [rows] with every Recently Added TV Shows card carrying its extras as loaded so far (an empty
         * [RecentlyAddedExtras] while they load), so it never shows the badge it would have elsewhere. Other rows are
         * returned as they are. A card whose extras haven't changed since the last call is the same object, so only the
         * changed cards are drawn again (a "View more" page has hundreds). Called from one coroutine at a time.
         */
        fun withExtras(
            rows: List<HomeRowLoadingState>,
            loaded: Loaded,
        ): List<HomeRowLoadingState> =
            rows.mapIndexed { index, row ->
                if (row !is HomeRowLoadingState.Success || showCards(row).isEmpty()) return@mapIndexed row
                val last = shown[index]?.takeIf { (input, _, _) -> input === row }
                last?.let { (_, with, output) -> if (with === loaded) return@mapIndexed output }
                val before = last?.third?.items
                val output =
                    row.copy(
                        items =
                            row.items.mapIndexed { i, item ->
                                if (item == null || item.type !in SHOW_KINDS) return@mapIndexed item
                                val extras =
                                    RecentlyAddedExtras(
                                        newCount = loaded.counts[item.id],
                                        seriesOverview =
                                            item.data.seriesId
                                                ?.let { loaded.overviews[it] }
                                                ?.takeIf { it.isNotBlank() },
                                    )
                                before?.getOrNull(i)?.takeIf { it.recentlyAdded == extras } ?: item.copy(recentlyAdded = extras)
                            },
                    )
                shown[index] = Triple(row, loaded, output)
                output
            }

        companion object {
            /** A card's latest batch: its episodes added within this long of its newest */
            val BATCH_WINDOW = 24.hours

            /** Episodes asked for at a time while counting; some shows have 600 or more */
            const val PAGE_SIZE = 100

            /** At most this many pages for one card (a fresh show with thousands of episodes stops here) */
            private const val MAX_PAGES = 20

            /** Cards counted at once */
            private const val MAX_PARALLEL = 2

            /** Yield cold-start episode-count fanout until Home's critical rows settle */
            private const val INITIAL_COUNT_DELAY_MS = 1_500L
            private const val INITIAL_OVERVIEW_DELAY_MS = 400L
            private const val MAX_DEFER_MS = 4_000L

            /** A card or show that failed is asked again after this long, on a later Home update */
            val RETRY_AFTER = 1.minutes

            /** A card's count is taken again after this long, on a later Home update */
            val COUNT_FRESH_FOR = 30.minutes

            private val SHOW_KINDS = setOf(BaseItemKind.SERIES, BaseItemKind.SEASON, BaseItemKind.EPISODE)

            /** Whether [row] is Recently Added TV Shows (or the older row of movies and shows, whose show cards are the same) */
            fun isShowsRow(row: HomeRowConfig?): Boolean =
                row is HomeRowConfig.RecentlyAddedCombined && row.collectionType != CollectionType.MOVIES

            /** Whether [item] is a card [requestCards] loads extras for */
            fun isShowCard(item: BaseItem?): Boolean = item != null && item.type in SHOW_KINDS

            /** [row]'s show cards, if it's Recently Added TV Shows and loaded */
            private fun showCards(row: HomeRowLoadingState): List<BaseItem> =
                if (row is HomeRowLoadingState.Success && isShowsRow(row.rowType) && row.items !is RequestPager<*>) {
                    row.items.filterNotNull().filter { it.type in SHOW_KINDS }
                } else {
                    emptyList()
                }
        }
    }
