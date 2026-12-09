package com.github.damontecres.wholphin.services

import android.content.Context
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.GetItemsFilter
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.ui.SlimItemFields
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import timber.log.Timber
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Streaming collection lists without waiting on the server.
 *
 * Each collection's members are fetched once, newest first, in one request (a snapshot). The snapshot is kept in
 * memory for the collections in use and saved to the app's cache directory, so it survives app
 * restarts. NEW, Popular, Trending and Top 10, and the ALL / MOVIES / SHOWS
 * filters, are then built from it instantly. Popular, Trending and Top 10 follow the server's saved
 * lists ([JustWatchRowService.serviceList]), or JustWatch's rankings matched here when it has none.
 * Snapshots older than [REFRESH_AFTER] are shown and refreshed in the background for next time, in memory as well as
 * on disk; older than [MAX_AGE] they're fetched again first. Watched and favourite changes made in the app since a
 * snapshot was taken are shown over it ([userDataChanged]).
 *
 * Opening a collection's page checks its snapshot against the server's member count ([opening], [isCurrent]): a
 * snapshot with another count isn't shown, the members are fetched again first (owner, 2026-12-07: Fox Nation said
 * "166 items" over the 32 it had that morning until the app was closed).
 *
 * Work runs in this service's own scope and is shared, so leaving a page or moving focus never
 * throws away a load, and asking again joins the load already running.
 */
@Singleton
class StreamingQuickListService
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val api: ApiClient,
        private val justWatchService: JustWatchService,
        private val justWatchRowService: JustWatchRowService,
        private val kidContentGuard: KidContentGuard,
    ) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val json = Json { ignoreUnknownKeys = true }

        @Serializable
        private data class SavedSnapshot(
            val savedAt: Long,
            val items: List<BaseItemDto>,
            /** Kid content rules: the rules the items were filtered by ([rulesTag]), null for adults */
            val rules: String? = null,
            /** [Snapshot.count]; null in snapshots saved before 2026-12-08 */
            val count: Int? = null,
        )

        private class Snapshot(
            val savedAt: Long,
            val items: List<BaseItem>,
            /**
             * How many members the server had when [items] were fetched, before the kid content rules removed any:
             * what [memberCount] answers while they're unchanged. Null if unknown
             */
            val count: Int?,
        ) {
            /** Members by "m:<tmdb id>" (movies) or "t:<tmdb id>" (shows). */
            val byTmdbId: Map<String, BaseItem> =
                items
                    .mapNotNull { item ->
                        val tmdbId = item.data.providerIds?.get("Tmdb") ?: return@mapNotNull null
                        (if (item.type == BaseItemKind.MOVIE) "m:" else "t:") + tmdbId to item
                    }.toMap()

            val byId: Map<UUID, BaseItem> = items.associateBy { it.id }
        }

        private data class Key(
            val userId: UUID,
            val collectionId: UUID,
            /** Kid content rules: see [rulesTag]; a snapshot saved under other rules (or none) isn't used */
            val rules: String?,
            /**
             * Review round 2: the session epoch the key was made in. A load or replay is only shown while it is still
             * the epoch, so a snapshot never reaches a session it wasn't made for (an adult's never reaches a kid)
             */
            val epoch: Long?,
        )

        /** Kid content rules (review round 1): a load whose session changed; nothing it got is shown or saved */
        private class StaleSessionException : IllegalStateException("The session changed during a snapshot load")

        /**
         * Kid content rules (review round 1): [items] as a kid session may see them now. Snapshots
         * live for hours, so their members are checked again through the rules (lookups cached for minutes); what
         * can't be decided now is hidden. Adults get [items] as they are.
         */
        private suspend fun visibleNow(
            key: Key,
            items: List<BaseItem>,
        ): List<BaseItem> {
            if (!inEpoch(key)) return emptyList()
            if (key.rules == null || items.isEmpty()) return items
            val visible = kidContentGuard.visibleIds(api, items.map { it.id })
            // Checked again after the lookups, right before the caller emits
            return if (inEpoch(key)) items.filter { it.id in visible } else emptyList()
        }

        /** Whether [key]'s session is still the current one (review round 2) */
        private fun inEpoch(key: Key): Boolean = key.epoch == null || kidContentGuard.epoch() == key.epoch

        /**
         * Kid content rules (contract section 10): the key carries the rules this session's lists are filtered by (null
         * for adults) and its epoch. Snapshots saved before the rules existed, or for another ceiling, are never shown to
         * a kid session.
         */
        private suspend fun key(
            userId: UUID,
            collectionId: UUID,
        ): Key {
            val session = kidContentGuard.sessionOf(api)
            return Key(userId, collectionId, session?.rules, session?.epoch)
        }

        private val lock = Mutex()

        /** Newest-first members loaded so far, and whether that's all of them. */
        data class Progress(
            val items: List<BaseItem>,
            val complete: Boolean,
            /** When the server was asked for [items]; changes made after it are shown over them */
            val takenAt: Long = 0,
        )

        private class Load(
            val progress: MutableStateFlow<Progress>,
            val result: Deferred<Snapshot>,
        )

        /** The few snapshots in use, least recently used first. */
        private val inMemory = LinkedHashMap<Key, Load>(MEMORY_SNAPSHOTS, .75f, true)

        /** Collections loading on screen; background prefetching waits for these. */
        private val foregroundLoads = MutableStateFlow(0)

        /** A page opening ([opening]): when, and the member count asked for then (null when there was nothing to check) */
        private class OpenCheck(
            val at: Long,
            val count: Deferred<Int?>,
        )

        /** Pages opened whose snapshot hasn't been checked yet, by member and collection; guarded by itself */
        private val openChecks = HashMap<Pair<UUID, UUID>, OpenCheck>()

        /** Snapshots being refreshed in the background ([refreshIfOld]); guarded by itself */
        private val refreshing = HashSet<Key>()

        /**
         * [collectionId]'s page is opening for [userId]: its list's snapshot is checked against the server's member count
         * before it's shown ([isCurrent]). The count is asked for now, while the page loads the collection itself, so the
         * list doesn't wait for it; only for a collection with a snapshot (only streaming collections have one).
         */
        fun opening(
            userId: UUID,
            collectionId: UUID,
        ) {
            val count =
                // Whether there's a snapshot is decided here, as the page opens (started on the caller's thread): run on the
                // IO pool, it sometimes came after the page's own first load had begun one, and counted for no reason
                scope.async(start = CoroutineStart.UNDISPATCHED) {
                    val loaded = lock.withLock { inMemory.keys.any { it.userId == userId && it.collectionId == collectionId } }
                    if (loaded || file(userId, collectionId).exists()) {
                        // The count itself on the IO pool, never the caller's thread
                        yield()
                        countOrNull(userId, collectionId)
                    } else {
                        null
                    }
                }
            synchronized(openChecks) {
                openChecks.values.removeAll { age(it.at) > OPEN_CHECK_KEEP.inWholeMilliseconds }
                openChecks[userId to collectionId] = OpenCheck(System.currentTimeMillis(), count)
            }
        }

        /**
         * Exposed for tests: waits for [collectionId]'s load in memory, if any, to finish. Its list is complete a moment
         * before it does, and a page opened in between shares it rather than checking its snapshot.
         */
        internal suspend fun awaitLoaded(
            userId: UUID,
            collectionId: UUID,
        ) = lock
            .withLock { inMemory.filterKeys { it.userId == userId && it.collectionId == collectionId }.values.map { it.result } }
            .forEach { it.join() }

        /** The collection's members newest first, as pages arrive, ending with the complete list. */
        fun newest(
            userId: UUID,
            collectionId: UUID,
        ): Flow<Progress> =
            flow {
                foregroundLoads.update { it + 1 }
                try {
                    val key = key(userId, collectionId)
                    emitAll(
                        snapshot(key).progress.transformWhile {
                            emit(it.copy(items = visibleNow(key, withChanges(key.userId, it.items, it.takenAt))))
                            !it.complete
                        },
                    )
                } finally {
                    foregroundLoads.update { it - 1 }
                }
            }

        /** [list] for the collection, honoring [filter]'s type selection (see [canFilterLocally]). */
        suspend fun items(
            userId: UUID,
            collectionId: UUID,
            justWatch: StreamingCollections.JustWatchLists?,
            list: StreamingQuickList,
            filter: GetItemsFilter,
        ): List<BaseItem> {
            val savedJob =
                justWatch
                    ?.takeIf { list != StreamingQuickList.NEW }
                    ?.let { scope.async { saved(userId, it.code, list) } }
            val key = key(userId, collectionId)
            val snapshot =
                try {
                    foregroundLoads.update { it + 1 }
                    snapshot(key).result.await()
                } finally {
                    foregroundLoads.update { it - 1 }
                }
            val members =
                if (justWatch == null || savedJob == null) {
                    snapshot.items
                } else {
                    val savedIds = savedJob.await()
                    val ranked =
                        when {
                            savedIds != null -> {
                                savedIds.mapNotNull { snapshot.byId[it] }
                            }

                            // A service only the server knows has no JustWatch packages to ask with
                            justWatch.packages.isEmpty() -> {
                                emptyList()
                            }

                            else -> {
                                justWatchService
                                    .ranked(justWatch.packages, list)
                                    .mapNotNull { snapshot.byTmdbId[(if (it.isMovie) "m:" else "t:") + it.tmdbId] }
                            }
                        }
                    ranked.distinctBy { it.id }
                }
            val types = filter.includeItemTypes
            val filtered = if (types.isNullOrEmpty()) members else members.filter { it.type in types }
            val visible = visibleNow(key, withChanges(key.userId, filtered, snapshot.savedAt))
            return if (list == StreamingQuickList.TOP_10) visible.take(10) else visible
        }

        /**
         * Watched and favourite changes made in the app or found by a streaming page's re-check, by "<user id>_<item id>":
         * when, and the server's answer. A snapshot taken before a change shows the change over it (owner, 2026-11-25:
         * "Mark as unwatched" on Netflix's page left the title marked watched, there and on every visit after, because
         * the page showed the saved snapshot). Saved beside the snapshots so they still apply after a restart; dropped
         * after [MAX_AGE], when no snapshot taken before them is shown any more.
         */
        @Serializable
        private data class Change(
            val at: Long,
            val userData: UserItemDataDto,
        )

        private val changesLock = Any()
        private var changes: MutableMap<String, Change>? = null

        /** The changes, read from the cache directory the first time; call with [changesLock] held */
        private fun changes(): MutableMap<String, Change> =
            changes ?: runCatching { json.decodeFromString<Map<String, Change>>(changesFile().readText()) }
                .getOrNull()
                .orEmpty()
                .filterValues { age(it.at) < MAX_AGE.inWholeMilliseconds }
                .toMutableMap()
                .also { changes = it }

        /**
         * [userId] changed [itemId]'s watched or favourite status, and the server answered [userData]: lists from
         * snapshots taken before now show it (FavoriteWatchManager calls this for every change made in the app).
         */
        fun userDataChanged(
            userId: UUID,
            itemId: UUID,
            userData: UserItemDataDto,
        ) = userDataChanged(userId, mapOf(itemId to userData))

        /** [userDataChanged] for several titles, eg those a streaming page's re-check found changed */
        fun userDataChanged(
            userId: UUID,
            userData: Map<UUID, UserItemDataDto>,
        ) {
            if (userData.isEmpty()) return
            synchronized(changesLock) {
                val all = changes()
                all.values.removeAll { age(it.at) >= MAX_AGE.inWholeMilliseconds }
                val now = System.currentTimeMillis()
                userData.forEach { (itemId, data) -> all["${userId}_$itemId"] = Change(now, data) }
            }
            scope.launch {
                synchronized(changesLock) {
                    runCatching {
                        changesFile().apply { parentFile?.mkdirs() }.writeText(json.encodeToString(changes().toMap()))
                    }.onFailure { Timber.w(it, "Couldn't save watched changes") }
                }
            }
        }

        /** [items] with [userId]'s changes made after [takenAt] */
        private fun withChanges(
            userId: UUID,
            items: List<BaseItem>,
            takenAt: Long,
        ): List<BaseItem> {
            val prefix = "${userId}_"
            val newer =
                synchronized(changesLock) {
                    changes().entries.mapNotNull { (key, change) ->
                        if (change.at > takenAt && key.startsWith(prefix)) key.removePrefix(prefix) to change.userData else null
                    }
                }.toMap()
            if (newer.isEmpty() || items.isEmpty()) return items
            return items.map { item -> newer[item.id.toString()]?.let { item.copy(data = item.data.copy(userData = it)) } ?: item }
        }

        /** Whether [filter] only chooses types, so [items] can apply it without the server. */
        fun canFilterLocally(filter: GetItemsFilter): Boolean = filter.copy(includeItemTypes = null) == GetItemsFilter()

        /**
         * Read the server's lists for [justWatch] ahead of time, or load JustWatch's rankings when it
         * has none; the snapshot loads with the page.
         */
        fun prefetch(
            userId: UUID,
            justWatch: StreamingCollections.JustWatchLists?,
        ) {
            justWatch ?: return
            scope.launch {
                val hasSaved = saved(userId, justWatch.code, StreamingQuickList.POPULAR) != null
                // A service only the server knows has no JustWatch packages to ask with
                if (hasSaved || justWatch.packages.isEmpty()) return@launch
                StreamingQuickList.entries
                    .filter { it != StreamingQuickList.NEW }
                    .forEach { list -> launch { runCatching { justWatchService.ranked(justWatch.packages, list) } } }
            }
        }

        private suspend fun saved(
            userId: UUID,
            code: String,
            list: StreamingQuickList,
        ): List<UUID>? =
            runCatching { justWatchRowService.serviceList(userId, code, list) }
                .onFailure { Timber.w(it, "Couldn't read the saved %s list", list) }
                .getOrNull()

        /** Guards [prefetchJob], [prefetchUser] and [prefetchDone]. */
        private val prefetchState = Any()
        private var prefetchJob: Job? = null
        private var prefetchUser: UUID? = null

        /** Whose lists the last complete [prefetchAll] pass was for (member, kid rules, session), and when it ended. */
        private var prefetchDone: Pair<Triple<UUID, String?, Long?>, Long>? = null

        /**
         * Save snapshots for [collectionIds] without one from the last [PREFETCH_REFRESH_AFTER],
         * one at a time after a short pause, so opening a streaming collection from Home is instant.
         * It waits while a collection is loading on screen.
         *
         * Home calls this after every load. Kept gentle on the server (2026-11): one pass at a time (a second Home
         * load used to start a second pass over the same lists), a pause after each list it fetches, and nothing at
         * all for [PREFETCH_PASS_EVERY] after a pass that fetched everything it needed.
         */
        fun prefetchAll(
            userId: UUID,
            collectionIds: List<UUID>,
        ) {
            synchronized(prefetchState) {
                if (prefetchJob?.isActive == true) {
                    if (prefetchUser == userId) return
                    // Another member's pass: theirs stops, this one starts
                    prefetchJob?.cancel()
                }
                prefetchUser = userId
                prefetchJob =
                    scope.launch {
                        val session = kidContentGuard.sessionOf(api)
                        val who = Triple(userId, session?.rules, session?.epoch)
                        val recent =
                            synchronized(prefetchState) { prefetchDone }
                                ?.let { (doneFor, at) -> doneFor == who && age(at) < PREFETCH_PASS_EVERY.inWholeMilliseconds }
                        if (recent == true) return@launch
                        delay(PREFETCH_DELAY)
                        var failed = false
                        collectionIds.forEach { collectionId ->
                            val key = key(userId, collectionId)
                            val savedAge = savedAge(key)
                            val loaded = lock.withLock { inMemory[key] } != null
                            if (!loaded && (savedAge == null || savedAge > PREFETCH_REFRESH_AFTER.inWholeMilliseconds)) {
                                runCatching { fetchAndSave(key, progress = null, background = true) }
                                    .onFailure {
                                        failed = true
                                        Timber.w(it, "Prefetch failed for %s", collectionId)
                                    }
                                delay(PREFETCH_PAUSE)
                            }
                        }
                        if (!failed) synchronized(prefetchState) { prefetchDone = who to System.currentTimeMillis() }
                    }
            }
        }

        private suspend fun snapshot(key: Key): Load =
            lock.withLock {
                // Kid content rules (review round 1): another session's loads stop here (they'd be rejected anyway)
                inMemory.keys
                    .filter { it.userId != key.userId || it.rules != key.rules || it.epoch != key.epoch }
                    .forEach { stale -> inMemory.remove(stale)?.result?.cancel() }
                // The first list of a page that just opened checks the snapshot against the server
                val opened = synchronized(openChecks) { openChecks.remove(key.userId to key.collectionId) }
                var previous: Snapshot? = null
                inMemory[key]?.let { existing ->
                    val result = existing.result
                    // Being loaded right now
                    if (!result.isCompleted) return@withLock existing
                    val snapshot = if (result.getCompletionExceptionOrNull() == null) result.getCompleted() else null
                    if (snapshot != null && age(snapshot.savedAt) < MAX_AGE.inWholeMilliseconds) {
                        if (opened == null) {
                            refreshIfOld(key, snapshot)
                            return@withLock existing
                        }
                        previous = snapshot
                    }
                }
                val count = opened?.takeIf { age(it.at) < OPEN_COUNT_FOR.inWholeMilliseconds }?.count
                val progress = MutableStateFlow(Progress(emptyList(), false))
                Load(progress, scope.async { load(key, progress, previous, count) }).also {
                    inMemory[key] = it
                    while (inMemory.size > MEMORY_SNAPSHOTS) inMemory.remove(inMemory.keys.first())
                }
            }

        /**
         * The snapshot for [key]: [previous] (the one in memory) or the saved one while it still has the server's members
         * ([isCurrent], using the [count] its page asked for if any), else the members fetched now.
         */
        private suspend fun load(
            key: Key,
            progress: MutableStateFlow<Progress>,
            previous: Snapshot?,
            count: Deferred<Int?>?,
        ): Snapshot =
            try {
                val current = previous ?: readSaved(key)?.takeIf { age(it.savedAt) < MAX_AGE.inWholeMilliseconds }
                if (current != null && isCurrent(key, current, count)) {
                    // Shown now; an old one is refreshed for next time
                    refreshIfOld(key, current)
                    progress.value = Progress(current.items, true, current.savedAt)
                    current
                } else {
                    fetchAndSave(key, progress, background = false)
                }
            } catch (ex: Exception) {
                // Let anything waiting on the progress finish
                progress.value = progress.value.copy(complete = true)
                throw ex
            }

        /**
         * Whether [snapshot] still has the server's members, by their count (owner, 2026-12-07): [count] if its page
         * asked for it, else one small request. The server applies the member's parental limits to the count, as it did
         * to the snapshot; the kid content rules filter the snapshot afterwards, so it's compared with
         * [Snapshot.count]. A count that can't be had within [CHECK_TIMEOUT] doesn't hold the list up: the snapshot is
         * shown. A count can stay the same while members change (one in, one out); [refreshIfOld] covers that.
         */
        private suspend fun isCurrent(
            key: Key,
            snapshot: Snapshot,
            count: Deferred<Int?>?,
        ): Boolean {
            val expected = snapshot.count ?: return false
            val started = System.currentTimeMillis()
            val now =
                withTimeoutOrNull(CHECK_TIMEOUT) {
                    count?.await() ?: countOrNull(key.userId, key.collectionId)
                }
            Timber.d(
                "Snapshot check for %s: %s members, the server %s (waited %s ms)",
                key.collectionId,
                expected,
                now,
                System.currentTimeMillis() - started,
            )
            if (now == null) return true
            if (now != expected) Timber.i("Snapshot for %s has %s members, the server %s: fetching again", key.collectionId, expected, now)
            return now == expected
        }

        /** [memberCount], or null if the server couldn't say */
        private suspend fun countOrNull(
            userId: UUID,
            collectionId: UUID,
        ): Int? =
            try {
                memberCount(userId, collectionId)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Couldn't count the members of %s", collectionId)
                null
            }

        /**
         * How many members [collectionId] has for [userId] now, asked the way a snapshot is fetched but without any of
         * them (0.01 s for Fox Nation's 166, 0.05-0.08 s for Netflix's 2,266 on the server, 2026-12-07). No items come
         * back, so the kid content rules remove none: it's the server's count.
         */
        private suspend fun memberCount(
            userId: UUID,
            collectionId: UUID,
        ): Int? {
            val started = System.currentTimeMillis()
            return GetItemsRequestHandler
                .execute(
                    api,
                    GetItemsRequest(
                        userId = userId,
                        parentId = collectionId,
                        includeItemTypes = StreamingCollections.types,
                        recursive = false,
                        limit = 0,
                        enableTotalRecordCount = true,
                        enableImages = false,
                        enableUserData = false,
                    ),
                ).content.totalRecordCount
                .also { Timber.d("Member count for %s: %s in %s ms", collectionId, it, System.currentTimeMillis() - started) }
        }

        /**
         * Fetch [snapshot]'s members again in the background if it's older than [REFRESH_AFTER], and from then on show
         * the new ones: in memory too, not only on disk, so a list kept in memory doesn't stay as it was for as long as
         * the app runs. One refresh at a time per list.
         */
        private fun refreshIfOld(
            key: Key,
            snapshot: Snapshot,
        ) {
            if (age(snapshot.savedAt) <= REFRESH_AFTER.inWholeMilliseconds) return
            if (!synchronized(refreshing) { refreshing.add(key) }) return
            scope.launch {
                try {
                    val fresh = fetchAndSave(key, progress = null, background = true)
                    lock.withLock {
                        // Only over an older snapshot still in memory for this session, never over a load under way
                        val shown = inMemory[key]?.result
                        val older =
                            shown != null &&
                                shown.isCompleted &&
                                shown.getCompletionExceptionOrNull() == null &&
                                shown.getCompleted().savedAt < fresh.savedAt
                        if (older && inEpoch(key)) {
                            inMemory[key] = Load(MutableStateFlow(Progress(fresh.items, true, fresh.savedAt)), CompletableDeferred(fresh))
                        }
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.w(ex, "Couldn't refresh the snapshot for %s", key.collectionId)
                } finally {
                    synchronized(refreshing) { refreshing.remove(key) }
                }
            }
        }

        /**
         * Fetch the members newest first, all in one request.
         *
         * Until 2026-11 this was a first page of 60 and then pages of 300, two at a time. The server works through the
         * whole collection for every request whatever its limit (about 1 ms per title, measured on a copy of the
         * server, 2026-11-12), so each page cost as much as the whole list: nine full passes for a list of 2,181.
         */
        private suspend fun fetchAndSave(
            key: Key,
            progress: MutableStateFlow<Progress>?,
            background: Boolean,
        ): Snapshot {
            val started = System.currentTimeMillis()
            // Kid content rules (review round 1): the session this load is for. Every page must have been made (and
            // filtered) for it, and it must still be the current one before anything is shown or saved
            val session = kidContentGuard.sessionOf(api)
            if (session != null && (session.userId != key.userId || session.rules != key.rules || session.epoch != key.epoch)) {
                throw StaleSessionException()
            }

            suspend fun stillCurrent() {
                if (session != null && kidContentGuard.sessionOf(api) != session) throw StaleSessionException()
            }

            // Let a collection being opened go first
            if (background) foregroundLoads.first { it == 0 }
            // No startIndex or limit: the whole list in one answer. A kid session's answer comes back already filtered
            val response =
                GetItemsRequestHandler.execute(
                    api,
                    GetItemsRequest(
                        userId = key.userId,
                        parentId = key.collectionId,
                        includeItemTypes = StreamingCollections.types,
                        recursive = false,
                        sortBy = listOf(ItemSortBy.PREMIERE_DATE, ItemSortBy.SORT_NAME),
                        sortOrder = listOf(SortOrder.DESCENDING, SortOrder.ASCENDING),
                        fields = SlimItemFields + ItemFields.PROVIDER_IDS,
                        enableTotalRecordCount = false,
                    ),
                )
            if (session != null && !session.made(kidContentGuard.sessionOf(response.headers))) throw StaleSessionException()
            // Before the kid content rules removed any: what the server counts ([memberCount]) while the members stay
            val count = response.content.items.size + (KidContentGuard.removedBy(response.headers) ?: 0)
            val items = response.content.items.distinctBy { it.id }
            Timber.d("Snapshot for %s: %s items in %s ms", key.collectionId, items.size, System.currentTimeMillis() - started)
            // The members as the server had them when asked: a change made while it answered is still shown over them
            val now = started
            stillCurrent()
            runCatching {
                file(key).apply { parentFile?.mkdirs() }.writeText(json.encodeToString(SavedSnapshot(now, items, key.rules, count)))
            }.onFailure { Timber.w(it, "Couldn't save snapshot for %s", key.collectionId) }
            val snapshot = Snapshot(now, items.map { BaseItem(it, true) }, count)
            progress?.value = Progress(snapshot.items, true, snapshot.savedAt)
            return snapshot
        }

        private fun readSaved(key: Key): Snapshot? =
            runCatching {
                file(key)
                    .takeIf { it.exists() }
                    ?.readText()
                    ?.let { json.decodeFromString<SavedSnapshot>(it) }
                    // Kid content rules: only a snapshot filtered by this session's rules
                    ?.takeIf { it.rules == key.rules }
                    ?.let { saved ->
                        // Saved before the count was: an adult's list is the server's whole answer
                        val count = saved.count ?: saved.items.size.takeIf { saved.rules == null }
                        Snapshot(saved.savedAt, saved.items.map { BaseItem(it, true) }, count)
                    }
            }.onFailure { Timber.w(it, "Couldn't read snapshot for %s", key.collectionId) }
                .getOrNull()

        private fun savedAge(key: Key): Long? =
            file(key).takeIf { it.exists() && (key.rules == null || readSaved(key) != null) }?.lastModified()?.let(::age)

        private fun age(time: Long) = System.currentTimeMillis() - time

        private fun file(key: Key) = file(key.userId, key.collectionId)

        private fun file(
            userId: UUID,
            collectionId: UUID,
        ) = File(context.cacheDir, "streaming-collections/${userId}_$collectionId.json")

        private fun changesFile() = File(context.cacheDir, "streaming-collections/changes.json")

        companion object {
            private const val MEMORY_SNAPSHOTS = 3
            private val REFRESH_AFTER = 30.minutes
            private val MAX_AGE = 24.hours

            /** How long a snapshot's list waits for the server's member count before showing it unchecked */
            private val CHECK_TIMEOUT = 2.seconds

            /** A member count asked for when a page opened is used for this long; after that the list asks again */
            private val OPEN_COUNT_FOR = 1.minutes

            /** A page opened this long ago whose list never used a snapshot (eg a non-streaming collection) is forgotten */
            private val OPEN_CHECK_KEEP = 30.minutes

            /** Home's background prefetch only refreshes lists older than this, to spare the server. */
            private val PREFETCH_REFRESH_AFTER = 6.hours
            private val PREFETCH_DELAY = 5.seconds

            /** Between two lists the background prefetch fetches, so the server isn't kept busy without a break. */
            private val PREFETCH_PAUSE = 2.seconds

            /** After a complete prefetch pass, Home loads don't start another for this long. */
            private val PREFETCH_PASS_EVERY = 30.minutes
        }
    }
