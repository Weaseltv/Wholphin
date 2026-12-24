package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.JustWatchHomeList
import com.github.damontecres.wholphin.ui.HomeItemFields
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.minutes

/**
 * Home's server-made rows (Trending Movies, Trending TV Shows, 90 Days Recently Released, Movie
 * Roulette: the server's smart collections of those names, [JustWatchHomeList]), the Movies and TV
 * Shows Recommended tabs' Top 10 rows for each streaming service, and the streaming service pages'
 * POPULAR / TRENDING / TOP 10 lists: each list's titles that are on the server, in ranked order.
 *
 * The server works the lists out: `justwatch-home.sh` on the media server fetches JustWatch's
 * rankings once a day, matches them to the library every 10 minutes, reads Home's smart
 * collections (refreshed daily) as often, and saves each list's item IDs
 * in every member's display preferences ([PREFS_ID], [PREFS_CLIENT]; one key per list, named after it
 * in lower case). The service pages' lists are kept apart in [STREAMING_PREFS_ID], so Home's read
 * stays small; Home's prefs also say which streaming collection has which lists ([SERVICE_CODES]).
 * The app reads them once per Home load and fetches the items as the member, so anything they can't
 * see drops out.
 */
@Singleton
class JustWatchRowService
    @Inject
    constructor(
        private val api: ApiClient,
        private val displayPreferencesService: DisplayPreferencesService,
    ) {
        private class PrefsEntry(
            val readAt: Long,
            val deferred: Deferred<Map<String, String?>>,
            val failed: AtomicBoolean,
        ) {
            val parsedIds = ConcurrentHashMap<String, List<UUID>>()

            @Volatile
            var serviceCodesParsed: Boolean = false

            @Volatile
            var serviceCodes: Map<String, String>? = null
        }

        private class HomeBatch(
            val prefs: PrefsEntry,
            val freshness: Long,
            val startedAt: Long,
            val items: Deferred<HomeBatchItems>,
            val failed: AtomicBoolean,
        )

        /** The titles found, and why the ones in a failed request aren't among them */
        private class HomeBatchItems(
            val found: Map<UUID, BaseItem>,
            val failures: Map<UUID, Exception>,
        )

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val lists = ConcurrentHashMap<Pair<UUID, String>, PrefsEntry>()
        private val homeBatches = ConcurrentHashMap<UUID, HomeBatch>()

        /**
         * The first [JustWatchHomeList.size] titles ranked by [list] that the member can watch.
         * Merges all 4 [JustWatchHomeList] rows into parallel `GetItems(ids = chunk)` requests.
         * [STREAMING_PREFS_ID] is prefetched after Home finishes refreshing via [prefetchStreamingLists].
         * A failed request fails only the lists that need one of its titles.
         */
        suspend fun items(
            userId: UUID,
            list: JustWatchHomeList,
        ): List<BaseItem> {
            val prefsEntry = prefsEntry(userId, PREFS_ID)
            val batch = homeBatch(userId, prefsEntry)
            val batchItems = batch.items.await()
            val prefs = prefsEntry.deferred.await()
            val ids = parsedIds(prefsEntry, prefs, list.name.lowercase())
            val items = mutableListOf<BaseItem>()
            for (id in ids) {
                if (items.size >= list.size) break
                batchItems.failures[id]?.let { throw it }
                batchItems.found[id]?.let(items::add)
            }
            return items
        }

        /** Start reading [STREAMING_PREFS_ID] alongside Home so opening a streaming service skips an RTT. */
        fun prefetchStreamingLists(userId: UUID) {
            prefsEntry(userId, STREAMING_PREFS_ID)
        }

        /**
         * A streaming service's top 10 movies or shows this week: the highest-ranked titles on JustWatch's
         * weekly chart for it that are in Movies or TV Shows. The server lists the chart 100 deep, so a row
         * fills up from further down when some of the top 10 aren't on the server, and stays empty (so it's
         * hidden) for a service without a weekly chart, like Showtime. [code] is the service's
         * [StreamingCollections.JustWatchLists.code].
         */
        suspend fun serviceTop10(
            userId: UUID,
            code: String,
            movies: Boolean,
        ): List<BaseItem> = ranked(userId, "top_10_${if (movies) "movies" else "shows"}_$code", 10)

        /** Parsed [SERVICE_CODES] map for [userId], or null when it can't be read; cached for the lifetime of the [PREFS_ID] read. */
        internal suspend fun serviceCodes(userId: UUID): Map<String, String>? {
            val entry = prefsEntry(userId, PREFS_ID)
            val prefs =
                try {
                    entry.deferred.await()
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    // Not kept as parsed: the next call reads them again
                    Timber.w(ex, "Couldn't read the streaming service codes")
                    return null
                }
            if (entry.serviceCodesParsed) return entry.serviceCodes
            val parsed =
                runCatching { StreamingCollections.parseServiceCodes(prefs[SERVICE_CODES]) }
                    .onFailure { Timber.w(it, "Couldn't read the streaming service codes") }
                    .getOrNull()
            entry.serviceCodes = parsed
            entry.serviceCodesParsed = true
            return parsed
        }

        /**
         * The streaming collection [collectionId] named [name]'s lists, by the server's [SERVICE_CODES]
         * when it has saved them, else by the built-in names ([StreamingCollections.justWatch]).
         */
        suspend fun serviceLists(
            userId: UUID,
            collectionId: UUID,
            name: String?,
        ): StreamingCollections.JustWatchLists? = StreamingCollections.justWatch(collectionId, name, serviceCodes(userId))

        /**
         * A streaming service page's POPULAR, TRENDING or TOP 10 list: the IDs of the service collection's
         * titles in ranked order (TOP 10 holds its first 10 movies and 10 shows), or null when the server
         * hasn't saved one. [code] is the service's [StreamingCollections.JustWatchLists.code].
         */
        suspend fun serviceList(
            userId: UUID,
            code: String,
            list: StreamingQuickList,
        ): List<UUID>? = serviceRanking(userId, code, list)?.ids

        internal class ServiceRanking(
            val ids: List<UUID>,
            val current: () -> Boolean,
        )

        /** A button may reuse the ranking only for the lifetime of this exact preferences read. */
        internal suspend fun serviceRanking(
            userId: UUID,
            code: String,
            list: StreamingQuickList,
        ): ServiceRanking? {
            val key = userId to STREAMING_PREFS_ID
            val entry = prefsEntry(userId, STREAMING_PREFS_ID)
            val prefs = entry.deferred.await()
            val prefKey = "service_${list.name.lowercase()}_$code"
            if (prefs[prefKey] == null) return null
            val ids = parsedIds(entry, prefs, prefKey)
            return ServiceRanking(ids) {
                val current = lists[key]
                current != null && current === entry &&
                    System.currentTimeMillis() - current.readAt in 0 until REUSE_FOR.inWholeMilliseconds
            }
        }

        private fun parsedIds(
            entry: PrefsEntry,
            prefs: Map<String, String?>,
            prefKey: String,
        ): List<UUID> =
            entry.parsedIds.computeIfAbsent(prefKey) {
                prefs[prefKey]
                    .orEmpty()
                    .split(',')
                    .mapNotNull { it.toUUIDOrNull() }
            }

        private fun homeBatch(
            userId: UUID,
            prefsEntry: PrefsEntry,
        ): HomeBatch {
            val now = System.currentTimeMillis()
            val freshness = HomeFreshness.mark()
            return homeBatches.compute(userId) { _, current ->
                if (current != null &&
                    current.prefs === prefsEntry &&
                    current.freshness == freshness &&
                    !current.failed.get() &&
                    !current.items.isCancelled &&
                    (!current.items.isCompleted || now - current.startedAt in 0 until HOME_BATCH_COALESCE_MS)
                ) {
                    current
                } else {
                    val failed = AtomicBoolean(false)
                    val task =
                        scope.async {
                            try {
                                val prefs = prefsEntry.deferred.await()
                                val distinctIds =
                                    JustWatchHomeList.entries
                                        .flatMap { parsedIds(prefsEntry, prefs, it.name.lowercase()) }
                                        .distinct()
                                val failures = ConcurrentHashMap<UUID, Exception>()
                                val chunks =
                                    coroutineScope {
                                        distinctIds
                                            .chunked(BATCH_CHUNK_SIZE)
                                            .map { chunk ->
                                                async {
                                                    try {
                                                        GetItemsRequestHandler
                                                            .execute(
                                                                api,
                                                                GetItemsRequest(
                                                                    userId = userId,
                                                                    ids = chunk,
                                                                    fields = HomeItemFields,
                                                                    imageTypeLimit = 1,
                                                                    enableTotalRecordCount = false,
                                                                ),
                                                            ).content.items
                                                    } catch (ex: CancellationException) {
                                                        throw ex
                                                    } catch (ex: Exception) {
                                                        // The next load, or the row's own retry, asks again
                                                        failed.set(true)
                                                        chunk.forEach { failures[it] = ex }
                                                        emptyList()
                                                    }
                                                }
                                            }.awaitAll()
                                    }
                                val fetched = LinkedHashMap<UUID, BaseItem>(distinctIds.size)
                                chunks.forEach { chunkItems ->
                                    chunkItems.forEach { dto ->
                                        fetched[dto.id] = BaseItem(dto, true)
                                    }
                                }
                                HomeBatchItems(fetched, failures)
                            } catch (ex: Throwable) {
                                failed.set(true)
                                throw ex
                            }
                        }
                    HomeBatch(prefsEntry, freshness, now, task, failed)
                }
            }!!
        }

        private suspend fun ranked(
            userId: UUID,
            key: String,
            size: Int,
        ): List<BaseItem> {
            val entry = prefsEntry(userId, PREFS_ID)
            val prefs = entry.deferred.await()
            val ids = parsedIds(entry, prefs, key)
            if (ids.isEmpty()) return emptyList()
            val items =
                GetItemsRequestHandler
                    .execute(
                        api,
                        GetItemsRequest(
                            userId = userId,
                            ids = ids,
                            fields = HomeItemFields,
                            imageTypeLimit = 1,
                            enableTotalRecordCount = false,
                        ),
                    ).content.items
                    .associateBy { it.id }
            // The server returns them in its own order, so put them back in ranked order
            return ids.mapNotNull { items[it] }.take(size).map { BaseItem(it, true) }
        }

        /** The member's saved lists in [prefsId], read once for all of Home's rows or a service page. */
        private fun prefsEntry(
            userId: UUID,
            prefsId: String,
        ): PrefsEntry =
            lists.compute(userId to prefsId) { _, current ->
                // A failed read counts as cancelled, so it's tried again
                current?.takeIf { entry ->
                    System.currentTimeMillis() - entry.readAt in 0 until REUSE_FOR.inWholeMilliseconds &&
                        !entry.failed.get() &&
                        !entry.deferred.isCancelled
                } ?: run {
                    val failed = AtomicBoolean(false)
                    val deferred =
                        scope.async {
                            try {
                                displayPreferencesService.getDisplayPreferences(userId, prefsId, PREFS_CLIENT).customPrefs
                            } catch (ex: Throwable) {
                                failed.set(true)
                                throw ex
                            }
                        }
                    PrefsEntry(System.currentTimeMillis(), deferred, failed)
                }
            }!!

        companion object {
            const val PREFS_ID = "justwatch-home"
            const val STREAMING_PREFS_ID = "justwatch-streaming"

            /** In [PREFS_ID]: "<collection id>=<code>,…" for each streaming collection with lists. */
            const val SERVICE_CODES = "service_codes"
            const val PREFS_CLIENT = "WeaselPlex"
            private val REUSE_FOR = 5.minutes
            private const val HOME_BATCH_COALESCE_MS = 5_000L
            private const val BATCH_CHUNK_SIZE = 50
        }
    }
