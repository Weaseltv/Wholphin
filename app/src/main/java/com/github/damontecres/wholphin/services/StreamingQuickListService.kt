package com.github.damontecres.wholphin.services

import android.content.Context
import android.system.Os
import androidx.annotation.VisibleForTesting
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.GetItemsFilter
import com.github.damontecres.wholphin.data.model.PolicyState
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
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
 * Work is shared by the visible page and any prefetch. Unclaimed checks can be cancelled.
 * Once a foreground count or bulk request has been sent, a quick Back and reopen can still join it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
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
            val byTmdbId: Map<String, BaseItem> by lazy {
                items
                    .mapNotNull { item ->
                        val tmdbId = item.data.providerIds?.get("Tmdb") ?: return@mapNotNull null
                        (if (item.type == BaseItemKind.MOVIE) "m:" else "t:") + tmdbId to item
                    }.toMap()
            }

            val byId: Map<UUID, BaseItem> by lazy { items.associateBy { it.id } }

            // Partition once, before the per-user watched overlay and the current visibility check.
            private val byType by lazy { items.groupBy { it.type } }

            fun selected(types: List<BaseItemKind>?): List<BaseItem> =
                when {
                    types.isNullOrEmpty() -> items
                    types.size == 1 -> byType[types.first()].orEmpty()
                    else -> items.filter { it.type in types }
                }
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
            val epoch: Long,
        )

        /** Kid content rules (review round 1): a load whose session changed; nothing it got is shown or saved */
        internal class StaleSessionException : IllegalStateException("The session changed during a snapshot load")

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
        private fun inEpoch(key: Key): Boolean = kidContentGuard.epoch() == key.epoch

        /**
         * Kid content rules (contract section 10): the key carries the rules this session's lists are filtered by (null
         * for adults) and its epoch. Snapshots saved before the rules existed, or for another ceiling, are never shown to
         * a kid session.
         */
        private suspend fun key(
            userId: UUID,
            collectionId: UUID,
        ): Key {
            val epoch = kidContentGuard.epoch()
            val session = kidContentGuard.sessionOf(api)
            if (session != null && (session.userId != userId || session.epoch != epoch)) throw StaleSessionException()
            return Key(userId, collectionId, session?.rules, epoch)
        }

        private val lock = Mutex()

        /** Newest-first members loaded so far, and whether that's all of them. */
        data class Progress(
            val items: List<BaseItem>,
            val complete: Boolean,
            /** When the server was asked for [items]; changes made after it are shown over them */
            val takenAt: Long = 0,
            /** Verified adult list size before the local type filter. No count from a hidden title. */
            val memberTotal: Int? = null,
            /** A nonblocking freshness check for this exact, complete adult selection. */
            val reusable: (() -> Boolean)? = null,
        )

        /** Shared by the speculative count, the claimed load and any replacement fetch. */
        private class Request(
            val trace: Long?,
            val openedAt: Long = Long.MAX_VALUE,
        ) {
            // Both stamps use revision, which increments synchronously on a deliberate open.
            // A re-entry can race the last dispatch of a request before its collector
            // attaches. An older, already-complete load must still be checked on every new open.
            @Volatile
            var finishedAt = 0L

            @Volatile
            var countSent = false
            val consumers = MutableStateFlow(0)

            suspend fun awaitConsumer() {
                if (PerfFeatures.streaming) consumers.first { it > 0 }
            }
        }

        private class Load(
            val progress: MutableStateFlow<Progress>,
            val result: Deferred<Snapshot>,
            val request: Request = Request(null),
            var abandonment: Job? = null,
            // Revoke on removal or replacement under lock. A D-pad button never waits for the cache mutex.
            val resident: AtomicBoolean = AtomicBoolean(true),
        ) {
            var consumers: Int
                get() = request.consumers.value
                set(value) {
                    request.consumers.value = value
                }
        }

        // A new page check, even one that fails, or a watched change invalidates earlier button answers.
        private val revision = AtomicLong()

        private fun reusable(
            key: Key,
            resident: AtomicBoolean,
            savedAt: Long,
            version: Long,
            ranking: (() -> Boolean)? = null,
        ): (() -> Boolean)? {
            if (!PerfFeatures.streaming || key.rules != null) return null
            return {
                val reason =
                    when {
                        !inEpoch(key) -> "streaming_reuse_epoch"
                        revision.get() != version -> "streaming_reuse_revision"
                        age(savedAt) !in 0 until REFRESH_AFTER.inWholeMilliseconds -> "streaming_reuse_age"
                        ranking?.invoke() == false -> "streaming_reuse_rank"
                        !resident.get() -> "streaming_reuse_evicted"
                        else -> null
                    }
                if (reason != null) PerfTrace.stage(reason)
                reason == null
            }
        }

        /** The few snapshots in use, least recently used first. */
        private val inMemory = LinkedHashMap<Key, Load>(MEMORY_SNAPSHOTS, .75f, true)

        /** Called under [lock]. Invalidate the previous buttons before publishing a new load. */
        private fun replaceLoad(
            key: Key,
            load: Load,
        ) {
            inMemory[key]?.resident?.set(false)
            inMemory[key] = load
        }

        /** Collections loading on screen; background prefetching waits for these. */
        private val foregroundLoads = MutableStateFlow(0)

        /** A page opening ([opening]): when, and the member count asked for then (null when there was nothing to check) */
        private class OpenCheck(
            val at: Long,
            val epoch: Long,
            val request: Request,
            val available: Deferred<Boolean>,
            val count: Deferred<CheckedCount?>,
            val saved: Deferred<DiskRead?>,
        ) {
            var owners = 1

            fun cancel() {
                available.cancel()
                saved.cancel()
                count.cancel()
            }
        }

        /** Pages opened whose snapshot hasn't been checked yet, by member and collection; guarded by itself */
        private val openChecks = HashMap<Pair<UUID, UUID>, OpenCheck>()

        // This slot never enters inMemory. Only opening() can take it, under openChecks.
        private class DiskRead(
            val key: Key,
            val snapshot: Snapshot?,
            val current: (() -> Boolean)? = null,
        )

        private class FocusedRead(
            val key: Key,
            val read: Deferred<DiskRead?>,
        )

        private var focused: FocusedRead? = null
        private var focusGeneration = 0L
        private val decodingTile = AtomicBoolean()

        /** The file can be atomically replaced with another of the same size and timestamp. JVM tests supply fileKey(). */
        @VisibleForTesting
        internal var focusedFileKey: (File) -> Any = { target -> Os.stat(target.path).run { st_dev to st_ino } }

        private data class FileStamp(
            val id: Any,
            val size: Long,
            val modified: Long,
            val write: Long?,
        )

        private fun identity(target: File) =
            runCatching {
                FileStamp(focusedFileKey(target), target.length(), target.lastModified(), latestWrite[target])
            }.getOrNull()

        /**
         * Home's settled tile may decode one private copy. Don't queue behind another decode or a foreground
         * action. The returned job lets tests wait for the read without exposing any titles to Home.
         */
        internal fun prepareFocused(
            repository: ServerRepository,
            owner: HomeSettingsOwner,
            collectionId: UUID,
        ): Job? {
            if (!PerfFeatures.streaming || owner.kid || owner.epoch != kidContentGuard.epoch()) return null
            val user = repository.currentUser ?: return null
            val policy = repository.currentUserDto?.policy ?: return null
            if (user.id != owner.userId || user.rowId <= 0 || user.policyState != PolicyState.ADULT || user.maxParentalRating != null ||
                user.accessToken.isNullOrBlank() || policy.isDisabled || policy.maxParentalRating != null ||
                (!policy.enableAllFolders && policy.enabledFolders.isNullOrEmpty())
            ) {
                return null
            }

            val key = Key(user.id, collectionId, null, owner.epoch)

            fun current(): Boolean {
                val dto = repository.currentUserDto
                return inEpoch(key) && repository.currentUser == user && dto?.id == user.id && dto.policy == policy
            }
            if (!current() || !lock.tryLock()) return null
            try {
                if (inMemory.containsKey(key) || synchronized(fetching) { fetching.containsKey(key) }) return null
                synchronized(openChecks) {
                    if (foregroundLoads.value != 0 || openChecks.isNotEmpty() || focused?.key == key ||
                        !decodingTile.compareAndSet(false, true)
                    ) {
                        return null
                    }
                    val trace = PerfTrace.token()
                    val read =
                        scope.async {
                            val session = kidContentGuard.sessionOf(api) ?: return@async null
                            if (session.userId != key.userId || session.epoch != key.epoch || session.rules != null || !current()) {
                                return@async null
                            }
                            val target = file(key)
                            val stamp = identity(target) ?: return@async null
                            if (stamp.size !in 1L..MAX_TILE_BYTES || age(stamp.modified) >= MAX_AGE.inWholeMilliseconds) return@async null
                            currentCoroutineContext().ensureActive()
                            PerfTrace.stage("streaming_tile_decode", trace)
                            val snapshot = readSaved(key) ?: return@async null

                            fun valid() = current() && identity(target) == stamp
                            if (!valid() || age(snapshot.savedAt) !in 0 until MAX_AGE.inWholeMilliseconds) return@async null
                            PerfTrace.stage("streaming_tile_ready", trace)
                            DiskRead(key, snapshot, ::valid)
                        }
                    read.invokeOnCompletion { decodingTile.set(false) }
                    focused = FocusedRead(key, read)
                    // A timer mustn't retain a superseded list while other tiles gain focus.
                    val generation = ++focusGeneration
                    scope.launch {
                        withTimeoutOrNull(8.seconds) { repository.sessionEpoch.first { it != owner.epoch } }
                        synchronized(openChecks) {
                            if (focusGeneration == generation) {
                                focused?.read?.cancel()
                                focused = null
                            }
                        }
                    }
                    return read
                }
            } finally {
                lock.unlock()
            }
        }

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
        ): AutoCloseable {
            val token = PerfTrace.token()
            val id = userId to collectionId
            val epoch = kidContentGuard.epoch()
            val check =
                synchronized(openChecks) {
                    val openedAt = revision.incrementAndGet()
                    val existing = openChecks[id]
                    if (PerfFeatures.streaming && existing != null && existing.epoch == epoch &&
                        age(existing.at) in 0 until OPEN_COUNT_FOR.inWholeMilliseconds
                    ) {
                        existing.owners++
                        return@synchronized existing
                    }

                    // A count belongs to a deliberate open. Merely crossing a tile starts no request.
                    openChecks.values.forEach { it.cancel() }
                    openChecks.clear()
                    val tile = focused?.takeIf { it.key == Key(userId, collectionId, null, epoch) }
                    if (tile == null) focused?.read?.cancel()
                    focused = null
                    PerfTrace.stage("streaming_queued", token)
                    val request = Request(token, openedAt)
                    val available =
                        scope.async {
                            if (kidContentGuard.epoch() != epoch) return@async false
                            val existing =
                                lock.withLock {
                                    inMemory.entries
                                        .firstOrNull { (key, _) ->
                                            key.userId == userId && key.collectionId == collectionId && key.epoch == epoch
                                        }?.value
                                }
                            // Even if an older file exists, a re-entry joins the active load without a second count.
                            // A fast collector can have installed this very request already. It still
                            // needs validation, which can run in parallel with either kind of disk read.
                            if (existing == null || existing.request === request) {
                                file(userId, collectionId).exists()
                            } else {
                                existing.result.isCompleted && existing.request.finishedAt < request.openedAt
                            }
                        }
                    val count =
                        scope.async {
                            if (available.await() && kidContentGuard.epoch() == epoch) {
                                checkCount(userId, collectionId, request)
                            } else {
                                null
                            }
                        }
                    val saved =
                        scope.async {
                            if (!available.await() || kidContentGuard.epoch() != epoch) return@async null
                            val key = key(userId, collectionId)
                            if (tile?.key == key) {
                                val copy =
                                    try {
                                        tile.read.await()
                                    } catch (ex: Exception) {
                                        currentCoroutineContext().ensureActive()
                                        null
                                    }
                                if (copy != null) return@async copy
                            }
                            if (lock.withLock { inMemory.containsKey(key) }) return@async null
                            PerfTrace.stage("streaming_decode_start", token)
                            val snapshot = readSaved(key)
                            PerfTrace.stage("streaming_decode_ready", token)
                            DiskRead(key, snapshot)
                        }
                    OpenCheck(System.currentTimeMillis(), epoch, request, available, count, saved).also { openChecks[id] = it }
                }
            val closed = AtomicBoolean()
            return AutoCloseable {
                if (!closed.compareAndSet(false, true)) return@AutoCloseable
                synchronized(openChecks) {
                    // Once claimed by snapshot(), the consumer's lifetime owns the work.
                    if (openChecks[id] === check && --check.owners == 0) {
                        openChecks.remove(id)
                        check.cancel()
                    }
                }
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

        /** A completed empty collection is distinct from a failed or denied load. */
        fun newest(
            userId: UUID,
            collectionId: UUID,
            types: List<BaseItemKind>? = null,
        ): Flow<Progress> =
            flow {
                val version = revision.get()
                val token = PerfTrace.token()
                val key = key(userId, collectionId)
                withLoad(key, token) { load ->
                    emitAll(
                        load.progress.transformWhile { progress ->
                            val complete = if (progress.complete) load.result.await() else null
                            val source =
                                when {
                                    complete != null -> complete.selected(types)
                                    types.isNullOrEmpty() -> progress.items
                                    else -> progress.items.filter { it.type in types }
                                }
                            if (!inEpoch(key)) throw StaleSessionException()
                            val items = visibleNow(key, withChanges(key.userId, source, progress.takenAt))
                            if (!inEpoch(key)) throw StaleSessionException()
                            if (progress.complete) PerfTrace.stage("streaming_filtered", token)
                            val total = if (key.rules == null) complete?.items?.size else null
                            val reuse =
                                if (total != null &&
                                    types.isNullOrEmpty()
                                ) {
                                    reusable(key, load.resident, progress.takenAt, version)
                                } else {
                                    null
                                }
                            emit(progress.copy(items = items, memberTotal = total, reusable = reuse))
                            !progress.complete
                        },
                    )
                }
            }

        private suspend fun <T> withLoad(
            key: Key,
            trace: Long?,
            use: suspend (Load) -> T,
        ): T {
            foregroundLoads.update { it + 1 }
            try {
                val load = snapshot(key, trace)
                try {
                    return use(load)
                } finally {
                    withContext(NonCancellable) {
                        lock.withLock {
                            load.consumers--
                            if (PerfFeatures.streaming && load.consumers == 0 && !load.result.isCompleted) {
                                // collectLatest releases the old type before subscribing to the next one.
                                // Give the replacement collector time to claim the same count or fetch.
                                // A sent scan still consumes server resources after Back. Keep
                                // background prefetch queued until it finishes or is reclaimed.
                                foregroundLoads.update { it + 1 }
                                val drain =
                                    scope.launch {
                                        delay(FILTER_HANDOFF_MS)
                                        // A count scans the same list as a bulk request. Stop draining as soon
                                        // as that request finishes, even if a replacement is waiting for a consumer.
                                        withTimeoutOrNull(REQUEST_DRAIN_MS) {
                                            while (!load.result.isCompleted && inEpoch(key)) {
                                                val sent =
                                                    load.request.countSent ||
                                                        synchronized(fetching) {
                                                            fetching[key]?.let { it.sent && load.request in it.callers.value } == true
                                                        }
                                                if (!sent) break
                                                withTimeoutOrNull(FILTER_HANDOFF_MS) { load.result.join() }
                                            }
                                        }
                                        lock.withLock {
                                            if (load.consumers == 0 && !load.result.isCompleted) {
                                                load.resident.set(false)
                                                inMemory.remove(key, load)
                                                load.result.cancel()
                                            }
                                        }
                                    }
                                load.abandonment = drain
                                drain.invokeOnCompletion { foregroundLoads.update { it - 1 } }
                            }
                        }
                    }
                }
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
            val items = rankedProgress(userId, collectionId, justWatch, list, filter).items
            return if (list == StreamingQuickList.TOP_10) items.take(10) else items
        }

        /** Keep the full visible ranking until the type buttons or server filters have been applied. */
        internal suspend fun rankedProgress(
            userId: UUID,
            collectionId: UUID,
            justWatch: StreamingCollections.JustWatchLists?,
            list: StreamingQuickList,
            filter: GetItemsFilter,
        ): Progress =
            coroutineScope {
                val version = revision.get()
                val token = PerfTrace.token()
                val key = key(userId, collectionId)
                val savedJob =
                    justWatch?.takeIf { list != StreamingQuickList.NEW }?.let {
                        async { saved(userId, it.code, list) }
                    }
                val (snapshot, resident) = withLoad(key, token) { it.result.await() to it.resident }
                val ranking = savedJob?.await()
                currentCoroutineContext().ensureActive()
                if (!inEpoch(key)) throw StaleSessionException()
                val members =
                    when {
                        justWatch == null || savedJob == null -> {
                            snapshot.items
                        }

                        ranking != null -> {
                            ranking.ids.mapNotNull { snapshot.byId[it] }.distinctBy { it.id }
                        }

                        justWatch.packages.isEmpty() -> {
                            emptyList()
                        }

                        else -> {
                            justWatchService
                                .ranked(justWatch.packages, list)
                                .mapNotNull { snapshot.byTmdbId[(if (it.isMovie) "m:" else "t:") + it.tmdbId] }
                                .distinctBy { it.id }
                        }
                    }
                val types = filter.includeItemTypes
                val filtered = if (types.isNullOrEmpty()) members else members.filter { it.type in types }
                val visible = visibleNow(key, withChanges(key.userId, filtered, snapshot.savedAt))
                if (!inEpoch(key)) throw StaleSessionException()
                Progress(
                    visible,
                    complete = true,
                    takenAt = snapshot.savedAt,
                    memberTotal = if (key.rules == null) snapshot.items.size else null,
                    reusable =
                        if (ranking != null &&
                            types.isNullOrEmpty()
                        ) {
                            reusable(key, resident, snapshot.savedAt, version, ranking.current)
                        } else {
                            null
                        },
                )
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
            // Requests can't outlive this process. Preserve the last edit across later passive answers.
            @Transient val lastEdit: Long = 0L,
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
        ) {
            synchronized(changesLock) {
                val all = changes()
                all["${userId}_$itemId"] = Change(System.currentTimeMillis(), userData, revision.incrementAndGet())
                saveChanges()
            }
        }

        /** Capture before sending a status request. Never wait for the changes file on the UI thread. */
        internal fun statusRevision(): Long = revision.get()

        /** Only overlay answers that haven't been superseded by a local edit. Keep the page's buttons reusable. */
        internal fun statusRechecked(
            userId: UUID,
            userData: Map<UUID, UserItemDataDto>,
            since: Long,
            epoch: Long,
        ): Map<UUID, UserItemDataDto> =
            synchronized(changesLock) {
                if (userData.isEmpty()) return@synchronized emptyMap()
                val all = changes()
                if (kidContentGuard.epoch() != epoch) return@synchronized emptyMap()
                val now = System.currentTimeMillis()
                val accepted =
                    buildMap {
                        for ((itemId, data) in userData) {
                            val key = "${userId}_$itemId"
                            val lastEdit = all[key]?.lastEdit ?: 0L
                            if (lastEdit > since) continue
                            all[key] = Change(now, data, lastEdit)
                            put(itemId, data)
                        }
                    }
                if (accepted.isNotEmpty()) saveChanges()
                accepted
            }

        /** Called with [changesLock] held. */
        private fun saveChanges() {
            changes().values.removeAll { age(it.at) >= MAX_AGE.inWholeMilliseconds }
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
                        if (change.at >= takenAt && key.startsWith(prefix)) key.removePrefix(prefix) to change.userData else null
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
                val hasSaved =
                    try {
                        justWatchRowService.serviceList(userId, justWatch.code, StreamingQuickList.POPULAR) != null
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.w(ex, "Could not prefetch saved rankings")
                        return@launch
                    }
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
        ): JustWatchRowService.ServiceRanking? =
            try {
                justWatchRowService.serviceRanking(userId, code, list)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                if (generateSequence<Throwable>(ex) { it.cause }.take(8).any {
                        (it is InvalidStatusException && it.status in 400..499) || it is KidContentGuard.StaleSessionException ||
                            it is javax.net.ssl.SSLException
                    }
                ) {
                    throw ex
                }
                Timber.w(ex, "Couldn't read the saved %s list", list)
                null
            }

        /** Guards [prefetchJob], [prefetchOwner] and [prefetchDone]. */
        private val prefetchState = Any()
        private var prefetchJob: Job? = null
        private var prefetchOwner: Pair<UUID, Long>? = null

        /** Whose lists the last [prefetchAll] pass was for (member, kid rules, session), and when it ended. */
        private var prefetchDone: Pair<Triple<UUID, String?, Long?>, Long>? = null

        /**
         * Save snapshots for [collectionIds] without one from the last [PREFETCH_REFRESH_AFTER],
         * one at a time after a short pause, so opening a streaming collection from Home is instant.
         * It waits while a collection is loading on screen.
         *
         * Home calls this after every load. Kept gentle on the server (2026-11): one pass at a time (a second Home
         * load used to start a second pass over the same lists), a pause after each list it fetches, and nothing at
         * all for [PREFETCH_PASS_EVERY] after a pass. Stop on the first failure. A real page open
         * never waits for this background interval.
         */
        fun prefetchAll(
            userId: UUID,
            collectionIds: List<UUID>,
        ) {
            schedulePrefetch(userId, collectionIds, PREFETCH_DELAY, PREFETCH_PAUSE)
        }

        internal fun schedulePrefetch(
            userId: UUID,
            collectionIds: List<UUID>,
            startDelay: Duration,
            pause: Duration,
        ): Job {
            val epoch = kidContentGuard.epoch()
            val owner = userId to epoch
            synchronized(prefetchState) {
                prefetchJob?.takeIf { it.isActive }?.let {
                    if (prefetchOwner == owner) return it
                    it.cancel()
                }
                prefetchOwner = owner
                return scope
                    .launch {
                        val session =
                            try {
                                kidContentGuard.sessionOf(api)
                            } catch (ex: CancellationException) {
                                throw ex
                            } catch (_: Exception) {
                                return@launch
                            }
                        if (epoch != kidContentGuard.epoch() ||
                            (session != null && (session.userId != userId || session.epoch != epoch))
                        ) {
                            return@launch
                        }
                        val who = Triple(userId, session?.rules, epoch)
                        val recent =
                            synchronized(prefetchState) { prefetchDone }
                                ?.let { (doneFor, at) -> doneFor == who && age(at) in 0 until PREFETCH_PASS_EVERY.inWholeMilliseconds }
                        if (recent == true) return@launch
                        delay(startDelay)
                        try {
                            for (collectionId in collectionIds.distinct()) {
                                foregroundLoads.first { it == 0 }
                                if (kidContentGuard.epoch() != epoch) return@launch
                                val key = key(userId, collectionId)
                                if (key.epoch != epoch || key.rules != session?.rules) return@launch
                                if (lock.withLock { inMemory.containsKey(key) }) continue
                                val savedAge = savedAge(key)
                                if (savedAge == null || savedAge > PREFETCH_REFRESH_AFTER.inWholeMilliseconds) {
                                    fetchAndSave(key, progress = null, request = null, prefetch = true)
                                    delay(pause)
                                }
                            }
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (_: StaleSessionException) {
                            return@launch
                        } catch (_: Exception) {
                            Timber.w("Stopped background collection refresh after a failed request")
                        }
                        synchronized(prefetchState) {
                            if (prefetchOwner == owner && kidContentGuard.epoch() == epoch) {
                                prefetchDone = who to System.currentTimeMillis()
                            }
                        }
                    }.also { prefetchJob = it }
            }
        }

        private suspend fun snapshot(
            key: Key,
            trace: Long?,
        ): Load =
            lock.withLock {
                if (!inEpoch(key)) throw StaleSessionException()
                // Kid content rules (review round 1): another session's loads stop here (they'd be rejected anyway)
                inMemory.keys
                    .filter { it.userId != key.userId || it.rules != key.rules || it.epoch != key.epoch }
                    .forEach { stale ->
                        inMemory.remove(stale)?.let {
                            it.resident.set(false)
                            it.abandonment?.cancel()
                            it.result.cancel()
                        }
                    }
                // The first list of a page that just opened checks the snapshot against the server
                val opened =
                    synchronized(openChecks) { openChecks.remove(key.userId to key.collectionId) }
                        ?.let {
                            // The preflight can finish before the list collector gets its key. Never
                            // turn an obsolete page open into a new load in a later session.
                            if (it.epoch != key.epoch || !inEpoch(key)) {
                                it.cancel()
                                throw StaleSessionException()
                            }
                            if (age(it.at) !in 0 until OPEN_COUNT_FOR.inWholeMilliseconds) {
                                it.cancel()
                                null
                            } else {
                                it
                            }
                        }
                if (!inEpoch(key)) {
                    opened?.cancel()
                    throw StaleSessionException()
                }
                var previous: Snapshot? = null
                inMemory[key]?.let { existing ->
                    existing.abandonment?.cancel()
                    existing.abandonment = null
                    val result = existing.result
                    // Being loaded right now
                    val done = result.isCompleted
                    val justFinished =
                        done && opened != null && existing.request.finishedAt >= opened.request.openedAt &&
                            result.getCompletionExceptionOrNull() !is CancellationException
                    if (!done || justFinished) {
                        opened?.cancel()
                        if (justFinished && result.getCompletionExceptionOrNull() == null) {
                            refreshIfOld(key, result.getCompleted())
                        }
                        existing.consumers++
                        PerfTrace.stage("streaming_joined", trace)
                        return@withLock existing
                    }
                    val snapshot = if (result.getCompletionExceptionOrNull() == null) result.getCompleted() else null
                    if (snapshot != null && age(snapshot.savedAt) < MAX_AGE.inWholeMilliseconds) {
                        if (opened == null) {
                            refreshIfOld(key, snapshot)
                            existing.consumers++
                            return@withLock existing
                        }
                        previous = snapshot
                    }
                }
                val progress = MutableStateFlow(Progress(emptyList(), false))
                val request = opened?.request ?: Request(trace)
                request.consumers.value = 1
                val job =
                    scope.async {
                        try {
                            load(key, progress, previous, opened, request)
                        } finally {
                            // A page that opened during a failed load must receive that same error.
                            // Otherwise a slightly late subscriber could immediately retry a 429.
                            if (PerfFeatures.streaming) request.finishedAt = revision.get()
                        }
                    }
                job.invokeOnCompletion { opened?.cancel() }
                Load(progress, job, request).also {
                    replaceLoad(key, it)
                    while (inMemory.size > MEMORY_SNAPSHOTS) {
                        // Prefer an idle snapshot. Never leave an evicted, unclaimed request running.
                        val victim =
                            inMemory.entries.firstOrNull { entry -> entry.value.result.isCompleted }
                                ?: inMemory.entries.firstOrNull { entry -> entry.value.consumers == 0 }
                                ?: inMemory.entries.first()
                        val removed = inMemory.remove(victim.key) ?: break
                        removed.resident.set(false)
                        if (removed.consumers == 0) {
                            removed.abandonment?.cancel()
                            removed.result.cancel()
                        }
                    }
                }
            }

        /**
         * The snapshot for [key]: [previous] (the one in memory) or the saved one while it still has the server's members
         * ([isCurrent], using the count [opened] asked for if any), else the members fetched now.
         */
        private suspend fun load(
            key: Key,
            progress: MutableStateFlow<Progress>,
            previous: Snapshot?,
            opened: OpenCheck?,
            request: Request,
        ): Snapshot =
            try {
                val early =
                    if (previous == null && opened != null) {
                        opened.saved.await()?.takeIf { read ->
                            // Reject an obsolete tile now, so the ordinary read overlaps the count. A
                            // replacement during the wait must also win. isCurrent still decides whether
                            // this snapshot may be used, including on an adult transport outage.
                            if (read.key != key) return@takeIf false
                            val valid = read.current ?: return@takeIf true
                            if (!valid()) return@takeIf false
                            opened.count.await()
                            valid()
                        }
                    } else {
                        null
                    }
                if (early?.current != null) PerfTrace.stage("streaming_tile_joined", request.trace)
                val current =
                    previous ?: (if (early != null) early.snapshot else readSaved(key))
                        ?.takeIf { age(it.savedAt) < MAX_AGE.inWholeMilliseconds }
                currentCoroutineContext().ensureActive()
                if (!inEpoch(key)) throw StaleSessionException()
                if (current != null && isCurrent(key, current, opened?.count, request)) {
                    if (!inEpoch(key)) throw StaleSessionException()
                    PerfTrace.stage(if (previous == null) "streaming_disk_hit" else "streaming_memory_hit", request.trace)
                    // Shown now; an old one is refreshed for next time
                    if (!PerfFeatures.streaming || request.consumers.value > 0) refreshIfOld(key, current)
                    progress.value = Progress(current.items, true, current.savedAt)
                    current
                } else {
                    opened?.count?.cancel()
                    // Keep a sent check joinable until this coroutine has consumed its answer.
                    // A mismatched or unusable snapshot now needs an interested page for the bulk.
                    request.countSent = false
                    // During a filter handoff the next collector can still take over. Back alone
                    // must never turn a completed validation into another server scan.
                    request.awaitConsumer()
                    fetchAndSave(key, progress, request)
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
         * [Snapshot.count]. A transport outage can leave a previously authorized adult snapshot
         * available. Access errors, stale sessions and invalid replies always fail closed. A timeout
         * while the check is still running cannot be treated as proof of an unchanged list.
         */
        private suspend fun isCurrent(
            key: Key,
            snapshot: Snapshot,
            count: Deferred<CheckedCount?>?,
            request: Request,
        ): Boolean {
            val expected = snapshot.count ?: return false
            val started = System.currentTimeMillis()
            // The SDK owns the transport timeout. An extra deadline would either publish while
            // authorization was still pending or start another expensive scan on a busy server.
            // No speculative query (for example a just-finished prefetch) is distinct from an outage.
            val checked =
                count?.await() ?: run {
                    request.awaitConsumer()
                    if (!inEpoch(key)) throw StaleSessionException()
                    checkCount(key.userId, key.collectionId, request)
                }
            if (!inEpoch(key)) throw StaleSessionException()
            val now = checked.total
            Timber.d(
                "Snapshot check for %s: %s members, the server %s (waited %s ms)",
                key.collectionId,
                expected,
                now,
                System.currentTimeMillis() - started,
            )
            if (now == null) {
                PerfTrace.stage("streaming_count_unavailable", request.trace)
                return key.rules == null
            }
            if (now != expected) {
                Timber.i("Snapshot has %s members, the server %s: fetching again", expected, now)
                return false
            }
            // A returned title absent from the saved list proves it changed even at equal totals.
            // The check is unsorted. It cannot establish the order or rule out changes elsewhere.
            if (checked.member != null && snapshot.items.none { it.id == checked.member }) {
                PerfTrace.stage("streaming_member_changed", request.trace)
                return false
            }
            return true
        }

        private class CheckedCount(
            val total: Int?,
            val member: UUID? = null,
        )

        /** A null total means the transport was unavailable. Never retry on 429 or denial. */
        private suspend fun checkCount(
            userId: UUID,
            collectionId: UUID,
            request: Request,
        ): CheckedCount {
            currentCoroutineContext().ensureActive()
            request.countSent = true
            PerfTrace.stage("streaming_count_start", request.trace)
            val result =
                try {
                    memberCount(userId, collectionId)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    val causes = generateSequence<Throwable>(ex) { it.cause }.take(8)
                    val status = causes.filterIsInstance<InvalidStatusException>().firstOrNull()?.status
                    if (status == 429) PerfTrace.stage("streaming_rate_limited", request.trace)
                    if (causes.any { it is KidContentGuard.StaleSessionException || it is javax.net.ssl.SSLException } ||
                        (status != null && status !in 500..599) ||
                        (status == null && causes.none { it is java.io.IOException })
                    ) {
                        throw ex
                    }
                    Timber.w("Collection count unavailable")
                    CheckedCount(null)
                }
            PerfTrace.stage("streaming_count_ready", request.trace)
            return result
        }

        /**
         * Keep a positive page size. Some servers interpret limit=0 as "return every title",
         * which made the TV decode the whole library for a count. Keep the one title ID too. The
         * local kid filter subtracts hidden entries from that total, so add back a removed probe
         * to compare like for like with the pre-filter count saved by [fetchMembers].
         */
        private suspend fun memberCount(
            userId: UUID,
            collectionId: UUID,
        ): CheckedCount {
            val started = System.currentTimeMillis()
            val response =
                GetItemsRequestHandler
                    .execute(
                        api,
                        GetItemsRequest(
                            userId = userId,
                            parentId = collectionId,
                            includeItemTypes = StreamingCollections.types,
                            recursive = false,
                            limit = 1,
                            enableTotalRecordCount = true,
                            enableImages = false,
                            enableUserData = false,
                        ),
                    )
            val count = response.content.totalRecordCount + (KidContentGuard.removedBy(response.headers) ?: 0)
            Timber.d("Member count for %s: %s in %s ms", collectionId, count, System.currentTimeMillis() - started)
            return CheckedCount(
                count,
                response.content.items
                    .firstOrNull()
                    ?.id,
            )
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
                    val fresh = fetchAndSave(key, progress = null, request = null)
                    lock.withLock {
                        // Only over an older snapshot still in memory for this session, never over a load under way
                        val shown = inMemory[key]?.result
                        val older =
                            shown != null &&
                                shown.isCompleted &&
                                shown.getCompletionExceptionOrNull() == null &&
                                shown.getCompleted().savedAt < fresh.savedAt
                        if (older && inEpoch(key)) {
                            replaceLoad(key, Load(MutableStateFlow(Progress(fresh.items, true, fresh.savedAt)), CompletableDeferred(fresh)))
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

        private inner class Fetch(
            key: Key,
            val origin: Request?,
        ) {
            // Written under fetching. A null entry is a prefetch that has already yielded to foreground work.
            val callers = MutableStateFlow<List<Request?>>(emptyList())
            var sent = false
            val job: Deferred<Snapshot> = scope.async(start = CoroutineStart.LAZY) { fetchMembers(key, this@Fetch) }

            suspend fun awaitCaller() {
                if (!PerfFeatures.streaming || callers.value.any { it == null || it.consumers.value > 0 }) return
                // Back may land during session resolution. Another page can join before the
                // first caller leaves, so waiting only on the original page can strand the new one.
                callers
                    .flatMapLatest { requests ->
                        when {
                            requests.isEmpty() -> flowOf(false)
                            null in requests -> flowOf(true)
                            else -> combine(requests.map { requireNotNull(it).consumers }) { counts -> counts.any { it > 0 } }
                        }
                    }.first { it }
            }
        }

        private val fetching = mutableMapOf<Key, Fetch>()
        private val writes = Mutex()
        private val writeSequence = AtomicLong()
        private val latestWrite = java.util.concurrent.ConcurrentHashMap<File, Long>()

        private suspend fun fetchAndSave(
            key: Key,
            progress: MutableStateFlow<Progress>?,
            request: Request?,
            prefetch: Boolean = false,
        ): Snapshot {
            // Wait before joining the shared job so a foreground open can never deadlock with prefetch.
            if (request == null) {
                foregroundLoads.first { it == 0 }
                if (!inEpoch(key)) throw StaleSessionException()
                // A visit during the disk check may already have fetched these titles.
                if (prefetch) lock.withLock { inMemory[key]?.result }?.let { return it.await() }
            }
            val task =
                synchronized(fetching) {
                    fetching.getOrPut(key) { Fetch(key, request) }.also {
                        it.callers.value += request
                    }
                }
            val snapshot =
                try {
                    task.job.await()
                } finally {
                    synchronized(fetching) {
                        task.callers.value -= request
                        if (task.callers.value.isEmpty()) {
                            fetching.remove(key, task)
                            if (PerfFeatures.streaming) task.job.cancel()
                        }
                    }
                }
            if (!inEpoch(key)) throw StaleSessionException()
            progress?.value = Progress(snapshot.items, true, snapshot.savedAt)
            return snapshot
        }

        /**
         * Fetch the members newest first, all in one request.
         *
         * Until 2026-11 this was a first page of 60 and then pages of 300, two at a time. The server works through the
         * whole collection for every request whatever its limit (about 1 ms per title, measured on a copy of the
         * server, 2026-11-12), so each page cost as much as the whole list: nine full passes for a list of 2,181.
         */
        private suspend fun fetchMembers(
            key: Key,
            fetch: Fetch,
        ): Snapshot {
            // The first caller owns these timings, even if a different page later joins the fetch.
            val trace = fetch.origin?.trace
            // Wall-clock timestamps can collide or move backwards while earlier saves are queued.
            val sequence = writeSequence.incrementAndGet()
            val started = System.currentTimeMillis()
            // Kid content rules (review round 1): the session this load is for. Every page must have been made (and
            // filtered) for it, and it must still be the current one before anything is shown or saved
            val session = kidContentGuard.sessionOf(api)
            if (session != null && (session.userId != key.userId || session.rules != key.rules || session.epoch != key.epoch)) {
                throw StaleSessionException()
            }

            suspend fun stillCurrent() {
                if (!inEpoch(key) || kidContentGuard.sessionOf(api) != session) throw StaleSessionException()
            }

            // No startIndex or limit: the whole list in one answer. A kid session's answer comes back already filtered
            fetch.awaitCaller()
            currentCoroutineContext().ensureActive()
            if (!inEpoch(key)) throw StaleSessionException()
            synchronized(fetching) { fetch.sent = true }
            PerfTrace.stage("streaming_bulk_start", trace)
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
            PerfTrace.stage("streaming_bulk_response", trace)
            currentCoroutineContext().ensureActive()
            val count = response.content.items.size + (KidContentGuard.removedBy(response.headers) ?: 0)
            val items = response.content.items.distinctBy { it.id }
            Timber.d("Snapshot for %s: %s items in %s ms", key.collectionId, items.size, System.currentTimeMillis() - started)
            // The members as the server had them when asked: a change made while it answered is still shown over them
            stillCurrent()
            val snapshot = Snapshot(started, streamingCards(items), count)
            PerfTrace.stage("streaming_list_ready", trace)
            currentCoroutineContext().ensureActive()
            val target = file(key)
            latestWrite.merge(target, sequence) { old, new -> maxOf(old, new) }
            scope.launch {
                writes.withLock {
                    if (latestWrite[target] != sequence || !inEpoch(key)) return@withLock
                    val temp = File(target.parentFile, target.name + ".tmp")
                    try {
                        stillCurrent()
                        target.parentFile?.mkdirs()
                        temp.writeText(json.encodeToString(SavedSnapshot(started, items, key.rules, count)))
                        stillCurrent()
                        if (inEpoch(key) && latestWrite[target] == sequence && !temp.renameTo(target)) {
                            Timber.w("Snapshot replacement failed")
                        }
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.w(ex, "Couldn't save snapshot for %s", key.collectionId)
                    } finally {
                        temp.delete()
                    }
                }
            }
            return snapshot
        }

        private suspend fun readSaved(key: Key): Snapshot? =
            try {
                file(key)
                    .takeIf { it.exists() }
                    ?.readText()
                    ?.let {
                        currentCoroutineContext().ensureActive()
                        json.decodeFromString<SavedSnapshot>(it)
                    }
                    // Kid content rules: only a snapshot filtered by this session's rules
                    ?.takeIf { it.rules == key.rules }
                    ?.let { saved ->
                        currentCoroutineContext().ensureActive()
                        // Saved before the count was: an adult's list is the server's whole answer
                        val count = saved.count ?: saved.items.size.takeIf { saved.rules == null }
                        Snapshot(saved.savedAt, streamingCards(saved.items), count)
                    }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Couldn't read streaming snapshot")
                null
            }

        private suspend fun savedAge(key: Key): Long? =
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
            private const val MAX_TILE_BYTES = 4L * 1024 * 1024
            private const val FILTER_HANDOFF_MS = 350L
            private const val REQUEST_DRAIN_MS = 30_000L
            private val REFRESH_AFTER = 30.minutes
            private val MAX_AGE = 24.hours

            /** A member count asked for when a page opened is used for this long; after that the list asks again */
            internal val OPEN_COUNT_FOR = 1.minutes

            /** Home's background prefetch only refreshes lists older than this, to spare the server. */
            private val PREFETCH_REFRESH_AFTER = 6.hours
            private val PREFETCH_DELAY = 5.seconds

            /** Between two lists the background prefetch fetches, so the server isn't kept busy without a break. */
            private val PREFETCH_PAUSE = 2.seconds

            /** After a complete prefetch pass, Home loads don't start another for this long. */
            private val PREFETCH_PASS_EVERY = 30.minutes
        }
    }

/**
 * Build the first three rows of details for each type off the UI thread. A filter
 * can jump directly to either kind, even when the first page only contains movies.
 * The snapshot still contains every title in the server's order.
 */
internal fun streamingCards(members: List<BaseItemDto>): List<BaseItem> {
    var movies = 0
    var shows = 0
    return members.map { dto ->
        val card = BaseItem(dto, true)
        val opening =
            when (card.type) {
                BaseItemKind.MOVIE -> movies++ < 24
                BaseItemKind.SERIES -> shows++ < 24
                else -> false
            }
        if (opening) card.ui
        card
    }
}
