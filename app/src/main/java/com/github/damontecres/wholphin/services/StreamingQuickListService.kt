package com.github.damontecres.wholphin.services

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.system.Os
import androidx.annotation.VisibleForTesting
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.GetItemsFilter
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.kids.isStaleSession
import com.github.damontecres.wholphin.ui.SlimItemFields
import com.github.damontecres.wholphin.util.DeviceMemory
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
import org.jellyfin.sdk.model.api.UserPolicy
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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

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
 * "166 items" over the 32 it had that morning until the app was closed). When a slow server hasn't answered after
 * [CHECK_WAIT], an adult sees the saved list meanwhile and the answer is applied when it comes ([settleLater]).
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
        private val serverRepository: ServerRepository,
    ) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val json = Json { ignoreUnknownKeys = true }

        internal var nanoTime: () -> Long = System::nanoTime

        @VisibleForTesting
        internal var checkWait: Duration = CHECK_WAIT

        private val memorySnapshotLimit: Int by lazy {
            runCatching { DeviceMemory.of(context) }.getOrDefault(DeviceMemory.COMPACT).streamingLists
        }

        @Serializable
        private data class SavedSnapshot(
            val savedAt: Long,
            val items: List<BaseItemDto>,
            /** Kid content rules: the rules the items were filtered by ([rulesTag]), null for adults */
            val rules: String? = null,
            /** [Snapshot.owner]. Keep it before the counts: [savedFor] reads those from the end of the file */
            val owner: String? = null,
            /** [Snapshot.count]; null in snapshots saved before 2026-12-08 */
            val count: Int? = null,
            /**
             * The tile's ChildCount this list was fetched for. It can count titles the list leaves out (episodes), so it
             * may never equal [count]; null if it wasn't known then
             */
            val childCount: Int? = null,
        )

        private class Snapshot(
            val savedAt: Long,
            val items: List<BaseItem>,
            /**
             * How many members the server had when [items] were fetched, before the kid content rules removed any:
             * what [memberCount] answers while they're unchanged. Null if unknown
             */
            val count: Int?,
            /** The server and access policy [items] were fetched for ([ownerOf]). Null if unknown, or not an adult's */
            val owner: String?,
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
            val byType: Map<BaseItemKind, List<BaseItem>> by lazy { items.groupBy { it.type } }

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
            /** Pre-partitioned members by type when [items] is the full unfiltered snapshot (same item references). */
            val byType: Map<BaseItemKind, List<BaseItem>>? = null,
        )

        /** Handle returned by [opening], optionally exposing a preflighted streaming header. */
        class Opening internal constructor(
            val header: Deferred<BaseItem?>?,
            private val total: suspend () -> Int?,
            private val onClose: () -> Unit,
        ) : AutoCloseable {
            /** The server's count of the collection's titles, asked for when the page opened. Null if it isn't known */
            internal suspend fun memberTotal(): Int? = total()

            override fun close() = onClose()
        }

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

            /**
             * Set when the saved list was shown before the server's count was known ([settleLater]): the list that
             * replaced it, null when it is still right, or the refusal it has to be taken away for
             */
            @Volatile
            var late: Deferred<Load?>? = null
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
        private val inMemory = LinkedHashMap<Key, Load>(DeviceMemory.ROOMY.streamingLists + 1, .75f, true)

        init {
            // A unit test's bare context has no callbacks
            runCatching {
                context.registerComponentCallbacks(
                    object : ComponentCallbacks2 {
                        override fun onTrimMemory(level: Int) = trimMemory()

                        @Deprecated("Deprecated in Java")
                        override fun onLowMemory() = trimMemory()

                        override fun onConfigurationChanged(newConfig: Configuration) = Unit
                    },
                )
            }
        }

        /** The system wants memory back: keep only the list used last. The others are still on disk. */
        private fun trimMemory() {
            scope.launch {
                lock.withLock {
                    inMemory.entries
                        .toList()
                        .dropLast(1)
                        .filter { (_, load) -> load.consumers == 0 && load.result.isCompleted }
                        .forEach { (key, load) ->
                            load.resident.set(false)
                            inMemory.remove(key)
                        }
                }
            }
        }

        @VisibleForTesting
        internal suspend fun listsInMemory(): Int = lock.withLock { inMemory.size }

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
            val header: Deferred<BaseItem?>? = null,
            val onCancelPrevalidation: (() -> Unit)? = null,
        ) {
            var owners = 1

            /** Cancel membership jobs once claimed/completed; leaves [header] alive for the page. */
            fun cancelMembership() {
                available.cancel()
                saved.cancel()
                count.cancel()
            }

            /** Cancel everything (unclaimed open closed, superseded open, or stale epoch). */
            fun cancelAll() {
                cancelMembership()
                header?.cancel()
                onCancelPrevalidation?.invoke()
            }
        }

        private data class PrevalidationSession(
            val serverId: UUID,
            val userId: UUID,
            val rowId: Int,
            val epoch: Long,
            val policy: UserPolicy,
            val freshnessMark: Long,
        )

        private data class CompletedPrevalidation(
            val collectionId: UUID,
            val session: PrevalidationSession,
            val startedAtNanos: Long,
            val hasSnapshot: Boolean,
            val count: CheckedCount?,
            val header: BaseItem,
        )

        private class PrevalidationEntry(
            val collectionId: UUID,
            val session: PrevalidationSession,
            val startedAtNanos: Long,
            val available: Deferred<Boolean>,
            val count: Deferred<CheckedCount?>,
            val header: Deferred<BaseItem?>,
            val countSent: AtomicBoolean,
            val epochWatcher: Job,
        ) {
            @Volatile
            var claimed = false

            @Volatile
            var settleJob: Job? = null

            fun cancelIfUnclaimed() {
                epochWatcher.cancel()
                if (!claimed) {
                    settleJob?.cancel()
                    available.cancel()
                    count.cancel()
                    header.cancel()
                }
            }
        }

        private class ValidPrevalidation(
            val completed: CompletedPrevalidation? = null,
            val entry: PrevalidationEntry? = null,
        )

        /** Pages opened whose snapshot hasn't been checked yet, by member and collection; guarded by itself */
        private val openChecks = HashMap<Pair<UUID, UUID>, OpenCheck>()

        /** Settled-tile adult pre-validation state; guarded by [openChecks]. */
        private var activePrevalidation: PrevalidationEntry? = null
        private val prevalidatedCache = LinkedHashMap<UUID, CompletedPrevalidation>(MAX_PREVALIDATED_CACHE + 1, .75f, true)
        private val prevalidationCooldown = HashMap<UUID, Pair<PrevalidationSession, Long>>()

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
                        withTimeoutOrNull(FOCUSED_TTL) { repository.sessionEpoch.first { it != owner.epoch } }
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

        /**
         * Strictly adult-only session descriptor for settled-tile pre-validation and header preflight.
         * Returns null for kids, unknown/unverified profiles, disabled policies, epoch mismatches, or
         * when [PerfTrace.controlServiceCache] is active.
         */
        private fun currentAdultPrevalidationSession(): PrevalidationSession? {
            if (!PerfFeatures.streaming || PerfTrace.controlServiceCache) return null
            val user = serverRepository.currentUser ?: return null
            if (user.rowId <= 0 ||
                user.policyState != PolicyState.ADULT ||
                user.maxParentalRating != null ||
                user.accessToken.isNullOrBlank()
            ) {
                return null
            }
            val dto = serverRepository.currentUserDto ?: return null
            val policy = dto.policy ?: return null
            if (dto.id != user.id ||
                policy.isDisabled ||
                policy.maxParentalRating != null ||
                (!policy.enableAllFolders && policy.enabledFolders.isNullOrEmpty())
            ) {
                return null
            }
            val epoch = kidContentGuard.epoch()
            if (serverRepository.sessionEpoch.value != epoch) return null
            return PrevalidationSession(
                serverId = user.serverId,
                userId = user.id,
                rowId = user.rowId,
                epoch = epoch,
                policy = policy,
                freshnessMark = HomeFreshness.mark(),
            )
        }

        /** Whether [opening] may preflight `streamingHeader` for [userId] in [epoch] (strictly adult-only). */
        private fun canPreflightHeader(
            userId: UUID,
            epoch: Long,
        ): Boolean {
            if (!PerfFeatures.streaming) return false
            val user = serverRepository.currentUser ?: return false
            if (user.id != userId ||
                user.rowId <= 0 ||
                user.policyState != PolicyState.ADULT ||
                user.maxParentalRating != null ||
                user.accessToken.isNullOrBlank()
            ) {
                return false
            }
            val dto = serverRepository.currentUserDto ?: return false
            val policy = dto.policy ?: return false
            if (dto.id != userId || !SavedHome.permitsSnapshot(policy)) return false
            return serverRepository.sessionEpoch.value == epoch && kidContentGuard.epoch() == epoch
        }

        /**
         * Settled-tile pre-validation on Home: strictly adult-only, per-tile cooldown, cancelled
         * immediately on focus change, profile switch, session epoch change, or [cancelPrevalidation].
         * Pre-fires `memberCount` (only when a snapshot exists) and `streamingHeader` in parallel and
         * caches the freshly validated result for [PREVALIDATE_TTL] so clicking OK either joins the
         * exact in-flight calls or consumes the fresh result while still enforcing every count, swap,
         * policy and profile check before first title publication.
         */
        fun prevalidateFocused(collectionId: UUID) {
            val session = currentAdultPrevalidationSession() ?: return
            val now = nanoTime()
            synchronized(openChecks) {
                purgeStalePrevalidationsLocked(session, now)
                if (foregroundLoads.value != 0 || openChecks.isNotEmpty()) return
                activePrevalidation?.let { current ->
                    if (current.collectionId == collectionId &&
                        current.session == session &&
                        now - current.startedAtNanos in 0 until PREVALIDATE_TTL_NANOS &&
                        !current.count.isCancelled &&
                        !current.header.isCancelled
                    ) {
                        return
                    }
                }
                prevalidatedCache[collectionId]?.let { cached ->
                    if (cached.session == session && now - cached.startedAtNanos in 0 until PREVALIDATE_TTL_NANOS) {
                        return
                    }
                    prevalidatedCache.remove(collectionId)
                }
                prevalidationCooldown[collectionId]?.let { (cdSession, lastAt) ->
                    if (cdSession.userId == session.userId &&
                        cdSession.epoch == session.epoch &&
                        now - lastAt in 0 until PREVALIDATE_COOLDOWN_NANOS
                    ) {
                        return
                    }
                }
                activePrevalidation?.cancelIfUnclaimed()
                activePrevalidation = null
                prevalidationCooldown[collectionId] = session to now

                val avail = CompletableDeferred<Boolean>()
                val countSent = AtomicBoolean(false)
                val countDeferred =
                    scope.async {
                        try {
                            if (BuildConfig.KID_PROFILES_ENABLED && kidContentGuard.currentPolicy() != null) {
                                avail.complete(false)
                                return@async null
                            }
                            val guardSession = kidContentGuard.sessionOf(api)
                            if (guardSession != null &&
                                (guardSession.userId != session.userId || guardSession.epoch != session.epoch || guardSession.rules != null)
                            ) {
                                avail.complete(false)
                                return@async null
                            }
                            if (currentAdultPrevalidationSession() != session) {
                                avail.complete(false)
                                return@async null
                            }
                            val hasSnapshot = hasSnapshotFor(session.userId, collectionId, session.epoch)
                            avail.complete(hasSnapshot)
                            if (!hasSnapshot || currentAdultPrevalidationSession() != session) return@async null
                            countSent.set(true)
                            try {
                                memberCount(session.userId, collectionId)
                            } catch (ex: CancellationException) {
                                throw ex
                            } catch (ex: Exception) {
                                classifyCountError(ex, trace = null)
                            }
                        } finally {
                            if (!avail.isCompleted) avail.complete(false)
                        }
                    }
                val headerDeferred =
                    scope.async {
                        if (BuildConfig.KID_PROFILES_ENABLED && kidContentGuard.currentPolicy() != null) return@async null
                        val guardSession = kidContentGuard.sessionOf(api)
                        if (guardSession != null &&
                            (guardSession.userId != session.userId || guardSession.epoch != session.epoch || guardSession.rules != null)
                        ) {
                            return@async null
                        }
                        if (currentAdultPrevalidationSession() != session) return@async null
                        fetchStreamingHeader(session.userId, collectionId, session.epoch, trace = null)
                    }
                lateinit var entry: PrevalidationEntry
                val epochWatcher =
                    scope.launch {
                        withTimeoutOrNull(PREVALIDATE_TTL) {
                            serverRepository.sessionEpoch.first { it != session.epoch }
                        }
                        if (serverRepository.sessionEpoch.value != session.epoch || kidContentGuard.epoch() != session.epoch) {
                            clearPrevalidations()
                        } else {
                            synchronized(openChecks) {
                                if (activePrevalidation === entry) {
                                    entry.cancelIfUnclaimed()
                                    activePrevalidation = null
                                }
                                prevalidatedCache[collectionId]?.takeIf { it.startedAtNanos == now }?.let {
                                    prevalidatedCache.remove(collectionId)
                                }
                            }
                        }
                    }
                entry =
                    PrevalidationEntry(
                        collectionId = collectionId,
                        session = session,
                        startedAtNanos = now,
                        available = avail,
                        count = countDeferred,
                        header = headerDeferred,
                        countSent = countSent,
                        epochWatcher = epochWatcher,
                    )
                activePrevalidation = entry
                entry.settleJob =
                    scope.launch {
                        val outcome =
                            runCatching {
                                val hasSnap = avail.await()
                                val checked = countDeferred.await()
                                val hdr = headerDeferred.await()
                                Triple(hasSnap, checked, hdr)
                            }.getOrNull()
                        synchronized(openChecks) {
                            if (activePrevalidation === entry) activePrevalidation = null
                            if (outcome != null) {
                                val (hasSnap, checked, hdr) = outcome
                                val stillFresh =
                                    hdr != null &&
                                        (!hasSnap || checked?.total != null) &&
                                        currentAdultPrevalidationSession() == session &&
                                        nanoTime() - now in 0 until PREVALIDATE_TTL_NANOS
                                if (stillFresh) {
                                    prevalidatedCache[collectionId] =
                                        CompletedPrevalidation(
                                            collectionId = collectionId,
                                            session = session,
                                            startedAtNanos = now,
                                            hasSnapshot = hasSnap,
                                            count = checked,
                                            header = hdr,
                                        )
                                    while (prevalidatedCache.size > MAX_PREVALIDATED_CACHE) {
                                        val eldest =
                                            prevalidatedCache.entries
                                                .iterator()
                                                .next()
                                                .key
                                        prevalidatedCache.remove(eldest)
                                    }
                                }
                            } else {
                                entry.epochWatcher.cancel()
                            }
                        }
                    }
            }
        }

        /** Cancel any in-flight unclaimed pre-validation (called on focus change or leaving Home). */
        fun cancelPrevalidation() {
            synchronized(openChecks) {
                activePrevalidation?.cancelIfUnclaimed()
                activePrevalidation = null
            }
        }

        @VisibleForTesting
        internal suspend fun awaitPrevalidation() {
            val entry = synchronized(openChecks) { activePrevalidation } ?: return
            runCatching { entry.settleJob?.join() }
            runCatching { entry.available.join() }
            runCatching { entry.count.join() }
            runCatching { entry.header.join() }
        }

        private fun clearPrevalidations() {
            synchronized(openChecks) {
                activePrevalidation?.cancelIfUnclaimed()
                activePrevalidation = null
                prevalidatedCache.clear()
                prevalidationCooldown.clear()
            }
        }

        private fun purgeStalePrevalidationsLocked(
            session: PrevalidationSession,
            now: Long,
        ) {
            activePrevalidation?.let { current ->
                if (current.session != session || now - current.startedAtNanos !in 0 until PREVALIDATE_TTL_NANOS) {
                    current.cancelIfUnclaimed()
                    activePrevalidation = null
                }
            }
            val cacheIt = prevalidatedCache.entries.iterator()
            while (cacheIt.hasNext()) {
                val item = cacheIt.next().value
                if (item.session != session || now - item.startedAtNanos !in 0 until PREVALIDATE_TTL_NANOS) {
                    cacheIt.remove()
                }
            }
            val cdIt = prevalidationCooldown.entries.iterator()
            while (cdIt.hasNext()) {
                val (cdSession, at) = cdIt.next().value
                if (cdSession.userId != session.userId ||
                    cdSession.epoch != session.epoch ||
                    now - at !in 0 until PREVALIDATE_COOLDOWN_NANOS
                ) {
                    cdIt.remove()
                }
            }
        }

        private fun takeValidPrevalidationLocked(
            collectionId: UUID,
            session: PrevalidationSession,
        ): ValidPrevalidation? {
            val now = nanoTime()
            purgeStalePrevalidationsLocked(session, now)
            prevalidatedCache[collectionId]?.let { cached ->
                if (cached.session == session && now - cached.startedAtNanos in 0 until PREVALIDATE_TTL_NANOS) {
                    return ValidPrevalidation(completed = cached)
                }
            }
            val active = activePrevalidation ?: return null
            if (active.collectionId == collectionId &&
                active.session == session &&
                now - active.startedAtNanos in 0 until PREVALIDATE_TTL_NANOS &&
                !active.count.isCancelled &&
                !active.header.isCancelled
            ) {
                val countFailed = active.count.isCompleted && active.count.getCompletionExceptionOrNull() != null
                val headerFailed = active.header.isCompleted && active.header.getCompletionExceptionOrNull() != null
                if (!countFailed && !headerFailed) {
                    return ValidPrevalidation(entry = active)
                }
            }
            return null
        }

        private suspend fun hasSnapshotFor(
            userId: UUID,
            collectionId: UUID,
            epoch: Long,
        ): Boolean {
            if (kidContentGuard.epoch() != epoch) return false
            val existing =
                lock.withLock {
                    inMemory.entries
                        .firstOrNull { (key, _) ->
                            key.userId == userId && key.collectionId == collectionId && key.epoch == epoch
                        }?.value
                }
            return if (existing == null) {
                file(userId, collectionId).exists()
            } else {
                existing.result.isCompleted && existing.result.getCompletionExceptionOrNull() == null
            }
        }

        private suspend fun fetchStreamingHeader(
            userId: UUID,
            collectionId: UUID,
            epoch: Long,
            trace: Long?,
        ): BaseItem? {
            currentCoroutineContext().ensureActive()
            if (kidContentGuard.epoch() != epoch) throw StaleSessionException()
            if (BuildConfig.KID_PROFILES_ENABLED && kidContentGuard.currentPolicy() != null) return null
            PerfTrace.stage("streaming_header_start", trace)
            val request =
                GetItemsRequest(
                    userId = userId,
                    includeItemTypes = listOf(BaseItemKind.BOX_SET),
                    ids = listOf(collectionId),
                    recursive = true,
                    tags = listOf(StreamingCollections.TAG),
                    fields = StreamingHeaderFields,
                    enableUserData = false,
                    enableTotalRecordCount = false,
                )
            val targeted = GetItemsRequestHandler.execute(api, request).content.items
            val listing =
                if (targeted.isEmpty()) {
                    currentCoroutineContext().ensureActive()
                    if (kidContentGuard.epoch() != epoch) throw StaleSessionException()
                    PerfTrace.stage("streaming_header_fallback", trace)
                    GetItemsRequestHandler.execute(api, request.copy(ids = null)).content.items
                } else {
                    targeted
                }
            if (kidContentGuard.epoch() != epoch) throw StaleSessionException()
            val checked = listing.singleOrNull { it.id == collectionId && StreamingCollections.isStreamingCollection(it) }
            return checked?.let { BaseItem(it.copy(childCount = null), false) }
        }

        private fun launchSavedRead(
            userId: UUID,
            collectionId: UUID,
            epoch: Long,
            token: Long?,
            available: Deferred<Boolean>,
            tile: FocusedRead?,
        ): Deferred<DiskRead?> =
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

        /** Snapshots being refreshed in the background ([refreshIfOld]); guarded by itself */
        private val refreshing = HashSet<Key>()

        /**
         * [collectionId]'s page is opening for [userId]: its list's snapshot is checked against the server's member count
         * before it's shown ([isCurrent]). The count (and streaming header for verified adults) is asked for now, while
         * the page loads, so the list doesn't wait for it; only for a collection with a snapshot (only streaming
         * collections have one).
         */
        fun opening(
            userId: UUID,
            collectionId: UUID,
        ): AutoCloseable = openingInternal(userId, collectionId, preflightHeader = true)

        /** Like [opening], without launching a speculative streaming header (for unknown deep-linked collections). */
        internal fun openingWithoutHeader(
            userId: UUID,
            collectionId: UUID,
        ): AutoCloseable = openingInternal(userId, collectionId, preflightHeader = false)

        private fun openingInternal(
            userId: UUID,
            collectionId: UUID,
            preflightHeader: Boolean,
        ): Opening {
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
                    openChecks.values.forEach { it.cancelAll() }
                    openChecks.clear()
                    val tile = focused?.takeIf { it.key == Key(userId, collectionId, null, epoch) }
                    if (tile == null) focused?.read?.cancel()
                    focused = null
                    PerfTrace.stage("streaming_queued", token)
                    val request = Request(token, openedAt)

                    // Check inMemory non-blockingly so memory hits skip the extra available/saved IO dispatch chain.
                    var memoryKnown = false
                    var memoryReady = false
                    var memoryInFlight = false
                    if (lock.tryLock()) {
                        try {
                            val mem =
                                inMemory.entries
                                    .firstOrNull { (key, _) ->
                                        key.userId == userId && key.collectionId == collectionId && key.epoch == epoch
                                    }?.value
                            memoryKnown = true
                            if (mem != null && mem.request !== request) {
                                if (!mem.result.isCompleted || mem.request.finishedAt >= request.openedAt ||
                                    mem.request.late?.isActive == true
                                ) {
                                    memoryInFlight = true
                                } else if (mem.result.getCompletionExceptionOrNull() == null) {
                                    memoryReady = true
                                }
                            }
                        } finally {
                            lock.unlock()
                        }
                    }

                    // Check for a fresh or in-flight adult pre-validation for this exact session/tile.
                    val adultSession = currentAdultPrevalidationSession()?.takeIf { it.userId == userId && it.epoch == epoch }
                    val prevalidated =
                        if (adultSession != null) {
                            takeValidPrevalidationLocked(collectionId, adultSession)
                        } else {
                            null
                        }
                    if (activePrevalidation != null && activePrevalidation !== prevalidated?.entry) {
                        activePrevalidation?.cancelIfUnclaimed()
                        activePrevalidation = null
                    }

                    val available: Deferred<Boolean>
                    val count: Deferred<CheckedCount?>
                    val saved: Deferred<DiskRead?>
                    val header: Deferred<BaseItem?>?
                    val onCancelPreval: (() -> Unit)?

                    if (prevalidated?.completed != null) {
                        PerfTrace.stage("streaming_prevalidate_hit", token)
                        val cached = prevalidated.completed
                        available = CompletableDeferred(cached.hasSnapshot)
                        count = CompletableDeferred(cached.count)
                        saved =
                            if (memoryReady || !cached.hasSnapshot) {
                                CompletableDeferred(null)
                            } else {
                                launchSavedRead(userId, collectionId, epoch, token, available, tile)
                            }
                        header = if (preflightHeader) CompletableDeferred(cached.header) else null
                        onCancelPreval = null
                    } else if (prevalidated?.entry != null) {
                        PerfTrace.stage("streaming_prevalidate_join", token)
                        val entry = prevalidated.entry
                        entry.claimed = true
                        if (entry.countSent.get()) request.countSent = true
                        available = entry.available
                        count = entry.count
                        saved =
                            if (memoryReady) {
                                CompletableDeferred(null)
                            } else {
                                launchSavedRead(userId, collectionId, epoch, token, available, tile)
                            }
                        header = if (preflightHeader) entry.header else null
                        onCancelPreval = {
                            synchronized(openChecks) {
                                if (activePrevalidation === entry) activePrevalidation = null
                            }
                            entry.epochWatcher.cancel()
                        }
                    } else {
                        onCancelPreval = null
                        when {
                            memoryInFlight -> {
                                available = CompletableDeferred(false)
                                count = CompletableDeferred(null)
                                saved = CompletableDeferred(null)
                            }

                            memoryReady -> {
                                // Memory hit: skip available & saved coroutines completely and go straight to count!
                                available = CompletableDeferred(true)
                                saved = CompletableDeferred(null)
                                count =
                                    scope.async {
                                        if (kidContentGuard.epoch() == epoch) {
                                            checkCount(userId, collectionId, request)
                                        } else {
                                            null
                                        }
                                    }
                            }

                            else -> {
                                val avail = CompletableDeferred<Boolean>()
                                available = avail
                                count =
                                    scope.async {
                                        try {
                                            val hasSnapshot =
                                                if (kidContentGuard.epoch() != epoch) {
                                                    false
                                                } else if (memoryKnown) {
                                                    file(userId, collectionId).exists()
                                                } else {
                                                    val mem =
                                                        lock.withLock {
                                                            inMemory.entries
                                                                .firstOrNull { (key, _) ->
                                                                    key.userId == userId && key.collectionId == collectionId &&
                                                                        key.epoch == epoch
                                                                }?.value
                                                        }
                                                    if (mem == null || mem.request === request) {
                                                        file(userId, collectionId).exists()
                                                    } else {
                                                        mem.result.isCompleted && mem.request.finishedAt < request.openedAt &&
                                                            mem.request.late?.isActive != true
                                                    }
                                                }
                                            avail.complete(hasSnapshot)
                                            if (hasSnapshot && kidContentGuard.epoch() == epoch) {
                                                checkCount(userId, collectionId, request)
                                            } else {
                                                null
                                            }
                                        } finally {
                                            if (!avail.isCompleted) avail.complete(false)
                                        }
                                    }
                                saved = launchSavedRead(userId, collectionId, epoch, token, available, tile)
                            }
                        }
                        header =
                            if (preflightHeader && PerfFeatures.streaming && canPreflightHeader(userId, epoch)) {
                                scope.async { fetchStreamingHeader(userId, collectionId, epoch, token) }
                            } else {
                                null
                            }
                    }

                    OpenCheck(
                        at = System.currentTimeMillis(),
                        epoch = epoch,
                        request = request,
                        available = available,
                        count = count,
                        saved = saved,
                        header = header,
                        onCancelPrevalidation = onCancelPreval,
                    ).also { openChecks[id] = it }
                }
            val closed = AtomicBoolean()

            suspend fun total(): Int? =
                try {
                    check.count
                        .await()
                        ?.total
                        .takeIf { kidContentGuard.epoch() == epoch }
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    null
                }
            return Opening(check.header, ::total) {
                if (!closed.compareAndSet(false, true)) return@Opening
                synchronized(openChecks) {
                    val remaining = --check.owners
                    // Once claimed by snapshot(), the consumer's lifetime owns the membership work.
                    if (openChecks[id] === check && remaining == 0) {
                        openChecks.remove(id)
                        check.cancelAll()
                    } else if (remaining == 0) {
                        check.header?.cancel()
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

        /**
         * A completed empty collection is distinct from a failed or denied load. A saved list shown before the server's
         * count was known comes without [Progress.reusable], and once more when it is.
         */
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
                    var unchecked = false
                    emitAll(
                        load.progress.transformWhile { progress ->
                            val late = if (progress.complete) load.request.late else null
                            unchecked = late?.isActive == true
                            // The check can be over by now: a refused list never gets here
                            val now = if (late != null && !unchecked) settled(load) else load
                            val source = if (now === load) progress else now.progress.value
                            emit(published(key, source, now, types, version, token, checked = !unchecked))
                            !progress.complete
                        },
                    )
                    if (unchecked) {
                        val now = settled(load)
                        emit(published(key, now.progress.value, now, types, version, token, checked = true))
                    }
                }
            }

        /** [progress] of [load] as the page may show it now */
        private suspend fun published(
            key: Key,
            progress: Progress,
            load: Load,
            types: List<BaseItemKind>?,
            version: Long,
            token: Long?,
            checked: Boolean,
        ): Progress {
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
                    checked &&
                    types.isNullOrEmpty()
                ) {
                    reusable(key, load.resident, progress.takenAt, version)
                } else {
                    null
                }
            val partitioned =
                if (complete != null && types.isNullOrEmpty() && key.rules == null && items === complete.items) {
                    complete.byType
                } else {
                    null
                }
            return progress.copy(items = items, memberTotal = total, reusable = reuse, byType = partitioned)
        }

        /** [load], or the list that replaced it once the server's late answer is in ([settleLater]). Fails when refused. */
        private suspend fun settled(load: Load): Load {
            val late = load.request.late ?: return load
            return try {
                late.await() ?: load
            } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive()
                throw StaleSessionException()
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
                        async { saved(userId, it, list) }
                    }
                val (snapshot, resident) =
                    withLoad(key, token) { load ->
                        load.result.await()
                        // A ranking is only built from a list the server has confirmed
                        settled(load).let { it.result.await() to it.resident }
                    }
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
         * Pre-build POPULAR, TRENDING and TOP_10 progress entries off-Main from an already-loaded adult
         * snapshot and cached server rankings (no extra snapshot fetch, count or JustWatch HTTP call).
         */
        internal suspend fun prebuildRankings(
            userId: UUID,
            collectionId: UUID,
            justWatch: StreamingCollections.JustWatchLists,
        ): Map<StreamingQuickList, Progress> {
            if (!PerfFeatures.streaming) return emptyMap()
            val version = revision.get()
            val key =
                try {
                    key(userId, collectionId)
                } catch (_: StaleSessionException) {
                    return emptyMap()
                }
            if (key.rules != null || !inEpoch(key)) return emptyMap()
            val loaded =
                lock.withLock {
                    val existing = inMemory[key] ?: return@withLock null
                    val res = existing.result
                    if (!res.isCompleted || res.getCompletionExceptionOrNull() != null) return@withLock null
                    res.getCompleted() to existing.resident
                } ?: return emptyMap()
            val (snapshot, resident) = loaded
            if (age(snapshot.savedAt) >= REFRESH_AFTER.inWholeMilliseconds) return emptyMap()
            val result = LinkedHashMap<StreamingQuickList, Progress>(PREBUILD_LISTS.size)
            for (list in PREBUILD_LISTS) {
                currentCoroutineContext().ensureActive()
                if (!inEpoch(key)) return emptyMap()
                val ranking =
                    try {
                        saved(userId, justWatch, list)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (_: Exception) {
                        return emptyMap()
                    } ?: continue
                val members = ranking.ids.mapNotNull { snapshot.byId[it] }.distinctBy { it.id }
                val overlaid = withChanges(key.userId, members, snapshot.savedAt)
                if (!inEpoch(key)) return emptyMap()
                val reuse = reusable(key, resident, snapshot.savedAt, version, ranking.current) ?: continue
                result[list] =
                    Progress(
                        items = overlaid,
                        complete = true,
                        takenAt = snapshot.savedAt,
                        memberTotal = snapshot.items.size,
                        reusable = reuse,
                    )
            }
            return result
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

        /** The server's own ranking; null if it has none, or couldn't be read while JustWatch's can stand in for it */
        private suspend fun saved(
            userId: UUID,
            justWatch: StreamingCollections.JustWatchLists,
            list: StreamingQuickList,
        ): JustWatchRowService.ServiceRanking? =
            try {
                justWatchRowService.serviceRanking(userId, justWatch.code, list)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                if (isRefusal(ex) || httpStatus(ex) == 429 || justWatch.packages.isEmpty()) throw ex
                Timber.w(ex, "Couldn't read the saved %s list", list)
                null
            }

        /** Guards [prefetchJob], [prefetchOwner], [prefetchDone] and [prefetchExpectedCounts]. */
        private val prefetchState = Any()
        private var prefetchJob: Job? = null
        private var prefetchOwner: Pair<UUID, Long>? = null
        private var prefetchExpectedCounts: Map<UUID, Int> = emptyMap()

        /** Whose lists the last [prefetchAll] pass was for (member, kid rules, session), and when it ended. */
        private var prefetchDone: Pair<Triple<UUID, String?, Long?>, Long>? = null

        /**
         * Save snapshots for [collectionIds] without one from the last [PREFETCH_REFRESH_AFTER],
         * one at a time after a short pause, so opening a streaming collection from Home is instant.
         * It waits while a collection is loading on screen.
         *
         * Home calls this after every load. Kept gentle on the server (2026-11): one pass at a time (a second Home
         * load used to start a second pass over the same lists), a pause after each list it fetches, and nothing at
         * all for [PREFETCH_PASS_EVERY] after a pass. One service that fails doesn't stop the others; the pass is then
         * tried again after [PREFETCH_RETRY_AFTER]. It stops when the server refuses or asks for fewer requests. A real
         * page open never waits for this background interval.
         */
        fun prefetchAll(
            userId: UUID,
            collectionIds: List<UUID>,
            expectedCounts: Map<UUID, Int> = emptyMap(),
        ) {
            schedulePrefetch(userId, collectionIds, PREFETCH_DELAY, PREFETCH_PAUSE, expectedCounts)
        }

        internal fun schedulePrefetch(
            userId: UUID,
            collectionIds: List<UUID>,
            startDelay: Duration,
            pause: Duration,
            expectedCounts: Map<UUID, Int> = emptyMap(),
        ): Job {
            val epoch = kidContentGuard.epoch()
            val owner = userId to epoch
            synchronized(prefetchState) {
                if (expectedCounts.isNotEmpty()) {
                    prefetchExpectedCounts =
                        if (prefetchOwner == owner) prefetchExpectedCounts + expectedCounts else expectedCounts
                } else if (prefetchOwner != owner) {
                    prefetchExpectedCounts = emptyMap()
                }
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
                        val knownCounts = synchronized(prefetchState) { prefetchExpectedCounts }
                        val anyCountDrift =
                            session?.rules == null &&
                                knownCounts.isNotEmpty() &&
                                collectionIds.distinct().any { cid ->
                                    val expected = knownCounts[cid] ?: return@any false
                                    val key = Key(userId, cid, null, epoch)
                                    savedFor(key, expected) == false
                                }
                        if (recent == true && !anyCountDrift) return@launch
                        delay(startDelay)
                        var failed = false
                        var failedInARow = 0

                        suspend fun refresh(key: Key) {
                            try {
                                fetchAndSave(key, progress = null, request = null, prefetch = true)
                                failedInARow = 0
                            } catch (ex: CancellationException) {
                                throw ex
                            } catch (ex: Exception) {
                                // Two services in a row: it's the server, which these large requests would only slow down
                                if (isRefusal(ex) || httpStatus(ex) == 429 || ++failedInARow == 2) throw ex
                                failed = true
                                Timber.w(ex, "Couldn't prefetch %s", key.collectionId)
                            }
                            delay(pause)
                        }
                        try {
                            val distinctIds = collectionIds.distinct()
                            val refreshedInPass = HashSet<UUID>()
                            for (collectionId in distinctIds) {
                                foregroundLoads.first { it == 0 }
                                if (kidContentGuard.epoch() != epoch) return@launch
                                val key = key(userId, collectionId)
                                if (key.epoch != epoch || key.rules != session?.rules) return@launch
                                if (lock.withLock { inMemory.containsKey(key) }) continue
                                val savedAge = savedAge(key)
                                val expected =
                                    if (key.rules == null) {
                                        synchronized(prefetchState) { prefetchExpectedCounts[collectionId] }
                                    } else {
                                        null
                                    }
                                val countMismatch = expected != null && savedFor(key, expected) != true
                                if (savedAge == null || savedAge > PREFETCH_REFRESH_AFTER.inWholeMilliseconds || countMismatch) {
                                    refreshedInPass.add(collectionId)
                                    refresh(key)
                                }
                            }
                            // If live childCounts arrived while earlier services were already checked, heal any missed drift.
                            if (session?.rules == null) {
                                val lateCounts = synchronized(prefetchState) { prefetchExpectedCounts }
                                for (collectionId in distinctIds) {
                                    if (collectionId in refreshedInPass) continue
                                    val expected = lateCounts[collectionId] ?: continue
                                    foregroundLoads.first { it == 0 }
                                    if (kidContentGuard.epoch() != epoch) return@launch
                                    val key = key(userId, collectionId)
                                    if (key.epoch != epoch || key.rules != null) return@launch
                                    if (lock.withLock { inMemory.containsKey(key) }) continue
                                    if (savedFor(key, expected) != true) {
                                        refresh(key)
                                    }
                                }
                            }
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (_: StaleSessionException) {
                            return@launch
                        } catch (_: Exception) {
                            failed = true
                            Timber.w("Stopped background collection refresh after a failed request")
                        }
                        synchronized(prefetchState) {
                            if (prefetchOwner == owner && kidContentGuard.epoch() == epoch) {
                                // After a failure the pass counts as old enough for a new one sooner
                                val spent = if (failed) PREFETCH_PASS_EVERY - PREFETCH_RETRY_AFTER else Duration.ZERO
                                prefetchDone = who to System.currentTimeMillis() - spent.inWholeMilliseconds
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
                            it.request.late?.cancel()
                        }
                    }
                // The first list of a page that just opened checks the snapshot against the server
                val opened =
                    synchronized(openChecks) { openChecks.remove(key.userId to key.collectionId) }
                        ?.let {
                            // The preflight can finish before the list collector gets its key. Never
                            // turn an obsolete page open into a new load in a later session.
                            if (it.epoch != key.epoch || !inEpoch(key)) {
                                it.cancelAll()
                                throw StaleSessionException()
                            }
                            if (age(it.at) !in 0 until OPEN_COUNT_FOR.inWholeMilliseconds) {
                                it.cancelAll()
                                null
                            } else {
                                it
                            }
                        }
                if (!inEpoch(key)) {
                    opened?.cancelAll()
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
                    // Shown while the server still counts: this page waits for that same answer
                    val checking = existing.request.late?.isActive == true
                    if (!done || justFinished || checking) {
                        opened?.cancelMembership()
                        if (justFinished && !checking && result.getCompletionExceptionOrNull() == null) {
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
                // A late check still needs the count
                job.invokeOnCompletion { if (request.late == null) opened?.cancelMembership() }
                Load(progress, job, request).also {
                    replaceLoad(key, it)
                    while (inMemory.size > memorySnapshotLimit) {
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
                val since = TimeSource.Monotonic.markNow()
                val early =
                    if (previous == null && opened != null) {
                        opened.saved.await()?.takeIf { read ->
                            // Reject an obsolete tile now, so the ordinary read overlaps the count. A
                            // replacement during the wait must also win. isCurrent still decides whether
                            // this snapshot may be used, including on an adult transport outage.
                            if (read.key != key) return@takeIf false
                            val valid = read.current ?: return@takeIf true
                            if (!valid()) return@takeIf false
                            if (read.snapshot?.let { mayShowUnchecked(key, it) } == true) {
                                answeredInTime(opened.count, since)
                            } else {
                                opened.count.await()
                            }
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
                val standing =
                    if (current == null) Standing.CHANGED else standing(key, current, opened?.count, request, since)
                if (current != null && standing != Standing.CHANGED) {
                    if (!inEpoch(key)) throw StaleSessionException()
                    PerfTrace.stage(if (previous == null) "streaming_disk_hit" else "streaming_memory_hit", request.trace)
                    // Shown now; an old one is refreshed for next time
                    if (standing == Standing.SAME && (!PerfFeatures.streaming || request.consumers.value > 0)) refreshIfOld(key, current)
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
                if (isDenied(ex)) file(key).delete()
                // Let anything waiting on the progress finish
                progress.value = progress.value.copy(complete = true)
                throw ex
            }

        /** A snapshot next to the server's count of its members. [UNCHECKED]: shown without knowing it, or before it is known */
        private enum class Standing { SAME, CHANGED, UNCHECKED }

        private suspend fun standing(
            key: Key,
            snapshot: Snapshot,
            count: Deferred<CheckedCount?>?,
            request: Request,
            since: TimeMark,
        ): Standing {
            if (snapshot.count == null) return Standing.CHANGED
            if (!mayShowUnchecked(key, snapshot)) return standing(key, snapshot, askedCount(key, count, request), request)
            // On its own, so it goes on when the list doesn't wait for it any longer
            val asked = scope.async { askedCount(key, count, request) }
            val answered =
                try {
                    answeredInTime(asked, since)
                } catch (ex: CancellationException) {
                    asked.cancel()
                    throw ex
                }
            if (answered) return standing(key, snapshot, asked.await(), request)
            PerfTrace.stage("streaming_count_late", request.trace)
            request.late = settleLater(key, snapshot, asked, request)
            return Standing.UNCHECKED
        }

        private fun standing(
            key: Key,
            snapshot: Snapshot,
            checked: CheckedCount,
            request: Request,
        ): Standing =
            when {
                !isCurrent(key, snapshot, checked, request) -> Standing.CHANGED

                // Nothing more is asked of a server that just turned the count away
                checked.failure != null -> Standing.UNCHECKED

                else -> Standing.SAME
            }

        /** The count [count] asked for when the page opened, else one small request */
        private suspend fun askedCount(
            key: Key,
            count: Deferred<CheckedCount?>?,
            request: Request,
        ): CheckedCount =
            // No speculative query (for example a just-finished prefetch) is distinct from an outage.
            count?.await() ?: run {
                request.awaitConsumer()
                if (!inEpoch(key)) throw StaleSessionException()
                checkCount(key.userId, key.collectionId, request)
            }

        /** Waits for [count] until [checkWait] after [since] */
        private suspend fun answeredInTime(
            count: Job,
            since: TimeMark,
        ): Boolean {
            if (count.isCompleted) return true
            val left = checkWait - since.elapsedNow()
            return left > Duration.ZERO &&
                withTimeoutOrNull(left) {
                    count.join()
                    true
                } == true
        }

        /**
         * The server and access policy a list of [key] belongs to, for a verified adult only; the member is in the file's
         * name. Null when that isn't known.
         */
        private fun ownerOf(key: Key): String? {
            if (key.rules != null) return null
            val session = currentAdultPrevalidationSession()?.takeIf { it.userId == key.userId && it.epoch == key.epoch } ?: return null
            // A mistyped password somewhere isn't another policy
            return runCatching {
                "${session.serverId}:${SavedLibraryRows.policyHash(session.policy.copy(invalidLoginAttemptCount = 0))}"
            }.getOrNull()
        }

        /**
         * Whether [snapshot] may be shown before the server has confirmed its members: only to the verified adult it was
         * fetched for, on the same server and under the same access policy. Anyone else waits for the answer.
         */
        private fun mayShowUnchecked(
            key: Key,
            snapshot: Snapshot,
        ): Boolean = snapshot.owner != null && snapshot.owner == ownerOf(key)

        /**
         * [shown] is on screen, but the server's count ([asked]) wasn't known yet. When it comes: null if the list is
         * still right, the list that replaces it if it isn't, and a failure if the member may not see it any more. The
         * list stays when the server can't be reached.
         */
        private fun settleLater(
            key: Key,
            shown: Snapshot,
            asked: Deferred<CheckedCount>,
            request: Request,
        ): Deferred<Load?> =
            scope.async {
                try {
                    val standing = standing(key, shown, asked.await(), request)
                    if (standing != Standing.CHANGED) {
                        if (standing == Standing.SAME && (!PerfFeatures.streaming || request.consumers.value > 0)) refreshIfOld(key, shown)
                        return@async null
                    }
                    request.countSent = false
                    if (PerfFeatures.streaming && request.consumers.value == 0) {
                        // The page is gone: the next one starts over
                        forget(key, request)
                        return@async null
                    }
                    val fresh = fetchAndSave(key, progress = null, request = request)
                    val load = Load(MutableStateFlow(Progress(fresh.items, true, fresh.savedAt)), CompletableDeferred(fresh))
                    lock.withLock {
                        if (!inEpoch(key)) throw StaleSessionException()
                        if (inMemory[key]?.request === request) replaceLoad(key, load) else load.resident.set(false)
                    }
                    load
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    forget(key, request)
                    if (isDenied(ex)) file(key).delete()
                    if (isDenied(ex) || isRefusal(ex) || !inEpoch(key)) throw ex
                    Timber.w(ex, "Couldn't replace the list of %s", key.collectionId)
                    null
                }
            }

        /** Drop the list [request] loaded, if it is still the one in memory */
        private suspend fun forget(
            key: Key,
            request: Request,
        ) {
            lock.withLock {
                val load = inMemory[key]
                if (load != null && load.request === request) {
                    load.resident.set(false)
                    inMemory.remove(key)
                }
            }
        }

        /**
         * Whether [snapshot] still has the server's members, by their count (owner, 2026-12-07). The server applies the
         * member's parental limits to the count, as it did to the snapshot; the kid content rules filter the snapshot
         * afterwards, so it's compared with [Snapshot.count]. When the server couldn't say, an adult keeps the list
         * unless it was fetched on another server or under another access policy. Refusals and stale sessions never get
         * here ([classifyCountError]).
         */
        private fun isCurrent(
            key: Key,
            snapshot: Snapshot,
            checked: CheckedCount,
            request: Request,
        ): Boolean {
            val expected = snapshot.count ?: return false
            if (!inEpoch(key)) throw StaleSessionException()
            val now = checked.total
            Timber.d("Snapshot check for %s: %s members, the server %s", key.collectionId, expected, now)
            if (now == null) {
                PerfTrace.stage("streaming_count_unavailable", request.trace)
                if (key.rules != null) {
                    checked.failure?.let { throw it }
                    return false
                }
                val owner = ownerOf(key)
                return snapshot.owner == null || owner == null || snapshot.owner == owner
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
            /** Why [total] is unknown, when that is more than an outage: a kid session never sees its list then */
            val failure: Exception? = null,
        )

        /** Only a refusal (or a stale session) takes a list away from an adult; a dropped connection or a busy server doesn't. */
        private fun classifyCountError(
            ex: Exception,
            trace: Long?,
        ): CheckedCount {
            val status = httpStatus(ex)
            if (status == 429) PerfTrace.stage("streaming_rate_limited", trace)
            if (isDenied(ex) || isRefusal(ex)) throw ex
            Timber.w("Collection count unavailable")
            val causes = generateSequence<Throwable>(ex) { it.cause }.take(8)
            val outage =
                if (status != null) {
                    status in 500..599
                } else {
                    causes.any { it is java.io.IOException } && causes.none { it is javax.net.ssl.SSLException }
                }
            return CheckedCount(null, failure = ex.takeUnless { outage })
        }

        /** A null total means the server couldn't say. Never asked again on 429 or denial. */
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
                    classifyCountError(ex, request.trace)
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

            val owner = ownerOf(key)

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
                        fields = if (PerfFeatures.streaming) StreamingMemberFields else SlimItemFields + ItemFields.PROVIDER_IDS,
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
            val snapshot = Snapshot(started, streamingCards(items), count, owner?.takeIf { it == ownerOf(key) })
            PerfTrace.stage("streaming_list_ready", trace)
            currentCoroutineContext().ensureActive()
            val childCount =
                synchronized(prefetchState) {
                    prefetchExpectedCounts[key.collectionId].takeIf {
                        key.rules == null && prefetchOwner == (key.userId to key.epoch)
                    }
                }
            val target = file(key)
            latestWrite.merge(target, sequence) { old, new -> maxOf(old, new) }
            scope.launch {
                writes.withLock {
                    if (latestWrite[target] != sequence || !inEpoch(key)) return@withLock
                    val temp = File(target.parentFile, target.name + ".tmp")
                    try {
                        stillCurrent()
                        target.parentFile?.mkdirs()
                        temp.writeText(json.encodeToString(SavedSnapshot(started, items, key.rules, snapshot.owner, count, childCount)))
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
                        Snapshot(saved.savedAt, streamingCards(saved.items), count, saved.owner)
                    }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Couldn't read streaming snapshot")
                null
            }

        private suspend fun savedAge(key: Key): Long? =
            file(key).takeIf { it.exists() && (key.rules == null || readSaved(key) != null) }?.lastModified()?.let(::age)

        /**
         * Whether an adult's saved list has [expected] titles, or was already fetched for a ChildCount of [expected]:
         * fetching it again would give the same list. Null without a saved count. A fast O(1) read of the file's tail,
         * without decoding the JSON item list.
         */
        private fun savedFor(
            key: Key,
            expected: Int,
        ): Boolean? {
            if (key.rules != null) return null
            val target = file(key)
            if (!target.exists()) return null
            return runCatching {
                java.io.RandomAccessFile(target, "r").use { raf ->
                    val len = raf.length()
                    if (len <= 0L) return@use null
                    val readLen = minOf(len, 96L).toInt()
                    raf.seek(len - readLen)
                    val buf = ByteArray(readLen)
                    raf.readFully(buf)
                    val tail = String(buf, Charsets.UTF_8)

                    fun number(regex: Regex) =
                        regex
                            .find(tail)
                            ?.groupValues
                            ?.getOrNull(1)
                            ?.toIntOrNull()
                    number(SAVED_COUNT_REGEX)?.let { it == expected || number(SAVED_CHILD_COUNT_REGEX) == expected }
                }
            }.getOrNull()
        }

        private fun age(time: Long) = System.currentTimeMillis() - time

        private fun file(key: Key) = file(key.userId, key.collectionId)

        private fun file(
            userId: UUID,
            collectionId: UUID,
        ) = File(context.cacheDir, "streaming-collections/${userId}_$collectionId.json")

        private fun changesFile() = File(context.cacheDir, "streaming-collections/changes.json")

        companion object {
            private val SAVED_COUNT_REGEX = Regex(""""count"\s*:\s*(\d+)""")
            private val SAVED_CHILD_COUNT_REGEX = Regex(""""childCount"\s*:\s*(\d+)""")
            private const val MAX_TILE_BYTES = 4L * 1024 * 1024
            private const val FILTER_HANDOFF_MS = 350L
            private const val REQUEST_DRAIN_MS = 30_000L
            private const val MAX_PREVALIDATED_CACHE = 4
            private val FOCUSED_TTL = 30.seconds
            internal val PREVALIDATE_TTL = 12.seconds
            internal const val PREVALIDATE_TTL_NANOS = 12_000_000_000L

            /** Longer than an answer lasts, so moving to and fro over the tiles doesn't ask about each one every time */
            internal const val PREVALIDATE_COOLDOWN_NANOS = 30_000_000_000L
            private val REFRESH_AFTER = 30.minutes
            private val MAX_AGE = 24.hours

            /** Streaming grids never show item details, so OVERVIEW is omitted from bulk snapshots. */
            internal val StreamingMemberFields =
                SlimItemFields.filterNot { it == ItemFields.OVERVIEW } + ItemFields.PROVIDER_IDS

            /** Minimal header fields required for a streaming collection page (no CHILD_COUNT). */
            internal val StreamingHeaderFields =
                listOf(
                    ItemFields.TAGS,
                    ItemFields.OVERVIEW,
                    ItemFields.GENRES,
                    ItemFields.TAGLINES,
                )

            private val PREBUILD_LISTS =
                listOf(
                    StreamingQuickList.POPULAR,
                    StreamingQuickList.TRENDING,
                    StreamingQuickList.TOP_10,
                )

            /** A member count asked for when a page opened is used for this long; after that the list asks again */
            internal val OPEN_COUNT_FOR = 1.minutes

            /** Home's background prefetch only refreshes lists older than this, to spare the server. */
            private val PREFETCH_REFRESH_AFTER = 6.hours
            private val PREFETCH_DELAY = 5.seconds

            /** Between two lists the background prefetch fetches, so the server isn't kept busy without a break. */
            private val PREFETCH_PAUSE = 2.seconds

            /** After a clean prefetch pass, Home loads don't start another for this long. */
            private val PREFETCH_PASS_EVERY = 30.minutes

            /** The same after a pass in which a request failed. */
            private val PREFETCH_RETRY_AFTER = 5.minutes

            /** How long a page waits for the server's count before an adult sees the saved list without it */
            private val CHECK_WAIT = 2500.milliseconds

            /** The server's answer behind [ex], if it was one */
            internal fun httpStatus(ex: Throwable): Int? =
                generateSequence(ex) { it.cause }
                    .take(8)
                    .filterIsInstance<InvalidStatusException>()
                    .firstOrNull()
                    ?.status

            /** Signed out, not allowed, or another session by now: nothing from before may stay on screen */
            internal fun isRefusal(ex: Throwable): Boolean =
                httpStatus(ex).let { it == 401 || it == 403 } || ex.isStaleSession() ||
                    generateSequence(ex) { it.cause }.take(8).any { it is StaleSessionException }

            /** The server won't give this collection to this member, or no longer has it: its saved list goes too */
            private fun isDenied(ex: Throwable): Boolean = httpStatus(ex) in listOf(401, 403, 404)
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
