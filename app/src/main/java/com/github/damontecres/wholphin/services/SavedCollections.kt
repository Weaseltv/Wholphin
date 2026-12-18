package com.github.damontecres.wholphin.services

import android.content.Context
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.CurrentUser
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.ApprovedHomeLayout
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.kids.isStaleSession
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.widget.card.AlphabetPickerView
import com.github.damontecres.wholphin.ui.AspectRatios
import com.github.damontecres.wholphin.ui.components.CollectionIndex
import com.github.damontecres.wholphin.ui.components.isKidOrUnknown
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.UserPolicy
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import timber.log.Timber
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/**
 * An adult's Collections grid snapshot on this TV, per server, profile incarnation, folder and live policy.
 *
 * Modeled directly on [SavedHome]'s partitioned CRC32 format (`WPC1`):
 * - Opening payload holds the first group (~24-30 cards) plus `collectionGroups` and scoping metadata;
 * - Tail payload (at `splitOffset`) holds the remaining slim [BaseItemDto] cards (without `overview` or `sortName`,
 *   retaining cached `childCount` and `userData` marks).
 *
 * Security rules (contract.md):
 * - Adults ONLY: gated by [PolicyState.ADULT], `maxParentalRating == null`, [SavedHome.permitsSnapshot], and
 *   [KidContentGuard.currentPolicy] == null on every read, publish, prewarm and write.
 * - Any kid or unauthorized detection purges both in-memory and disk snapshots for that profile.
 * - Scoped by `serverId`, `userId`, `profileRowId`, `folderId`, `SHA-256(UserPolicy)`, `BuildConfig.VERSION_CODE`,
 *   [DISPLAY_ORDER_VERSION], `useSeriesForPrimary`, and [MAX_AGE].
 */
@Singleton
class SavedCollections
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val api: ApiClient,
        private val serverRepository: ServerRepository,
        private val kidContentGuard: KidContentGuard,
        private val imageUrlService: ImageUrlService,
    ) {
        @Serializable
        data class Saved(
            val serverId: String,
            val userId: String,
            /** Saved profile row id: removing and re-adding a profile allocates a new row id. */
            val profileRowId: Int,
            val folderId: String,
            val policyHash: String,
            val versionCode: Int,
            val displayOrderVersion: Int,
            val useSeriesForPrimary: Boolean,
            val savedAt: Long,
            val collectionGroups: List<String>,
            val items: List<BaseItemDto>,
        ) {
            /** In-process only. Any write or purge invalidates in-flight reads. */
            @Transient
            internal var readRevision: Long? = null

            /** Present only when decoded with `preview = true` and a tail exists. */
            @Transient
            internal var deferredTail: DeferredTail? = null
        }

        @Serializable
        private class Header(
            val opening: Saved,
            val totalCount: Int,
        )

        internal class DeferredTail(
            private val bytes: ByteArray,
            private val offset: Int,
            private val expectedCount: Int,
        ) {
            var discardCorrupt: (() -> Unit)? = null

            fun decode(): List<BaseItemDto> {
                val tail = json.decodeFromString<List<BaseItemDto>>(bytes.decodeToString(offset))
                require(tail.size == expectedCount)
                return tail
            }
        }

        internal data class MemoryKey(
            val epoch: Long,
            val serverId: UUID,
            val userId: UUID,
            val profileRowId: Int,
            val folderId: UUID,
            val useSeriesForPrimary: Boolean,
        )

        internal data class MemoryEntry(
            val index: CollectionIndex,
            val policyHash: String,
            val savedAtMillis: Long,
            val loadedAtNanos: Long,
            val fromDisk: Boolean,
            val freshnessMark: Long,
        )

        private data class PrewarmTarget(
            val epoch: Long,
            val serverId: UUID,
            val userId: UUID,
            val profileRowId: Int,
            val folderId: UUID,
        )

        /** Exposed for tests */
        internal var clock: () -> Long = System::currentTimeMillis
        internal var nanoClock: () -> Long = System::nanoTime
        internal var prewarmNetworkDelayMs: Long = DEFAULT_PREWARM_NETWORK_DELAY_MS

        private val memoryCache = ConcurrentHashMap<MemoryKey, MemoryEntry>()
        private val prewarmLock = Any()
        private var prewarmTarget: PrewarmTarget? = null
        private var prewarmJob: Job? = null
        private val observedCardWidthPx = AtomicInteger(0)

        /** Record the actual measured grid card width so Coil preloads hit the exact memory cache key. */
        internal fun recordCardWidth(widthPx: Int) {
            if (widthPx > 0) observedCardWidthPx.set(widthPx)
        }

        /** Whether the active session has no kid content rules. */
        suspend fun adultSession(): Boolean = kidContentGuard.currentPolicy() == null

        private fun isAdultProfile(
            user: JellyfinUser,
            policy: UserPolicy?,
        ): Boolean {
            if (isKidOrUnknown(user) || user.policyState != PolicyState.ADULT ||
                user.maxParentalRating != null || user.accessToken.isNullOrBlank()
            ) {
                return false
            }
            if (policy == null || !SavedHome.permitsSnapshot(policy) ||
                policy.isDisabled || policy.maxParentalRating != null
            ) {
                return false
            }
            return true
        }

        private fun purgeIfRestricted(
            user: JellyfinUser,
            policy: UserPolicy?,
        ) {
            val restricted =
                user.policyState == PolicyState.KID ||
                    user.maxParentalRating != null ||
                    policy?.maxParentalRating != null ||
                    policy?.isDisabled == true
            if (restricted) {
                purgeUser(user.serverId, user.id, user.rowId)
            }
        }

        /**
         * Coordinated hook called by Home after an adult Home refresh completes.
         *
         * Decodes any valid disk snapshot into the in-memory Collections cache (so the first Collections open
         * is an instant memory hit) and preloads the first [PRELOAD_POSTER_COUNT] opening Collection posters
         * into Coil's memory cache. When no fresh snapshot exists (absent or older than [PREWARM_REFRESH_AGE],
         * and not running in benchmark mode), yields briefly and performs a low-priority slim background fetch
         * to populate memory and disk. Cancels/aborts immediately on any session change.
         */
        fun prewarmAfterHome(
            scope: CoroutineScope,
            user: CurrentUser,
            folderId: UUID,
        ) {
            if (BuildConfig.FLAVOR != "weaselfin" || !PerfFeatures.collections) return
            val jellyfinUser = user.user
            val server = user.server
            if (server.id != jellyfinUser.serverId) return

            val epoch = serverRepository.sessionEpoch.value
            val current = serverRepository.currentUser
            val dto = serverRepository.currentUserDto
            val policy = dto?.policy
            if (!isAdultProfile(jellyfinUser, policy)) {
                purgeIfRestricted(jellyfinUser, policy)
                return
            }
            if (current == null || current.id != jellyfinUser.id || current.serverId != jellyfinUser.serverId ||
                current.rowId != jellyfinUser.rowId || current.accessToken != jellyfinUser.accessToken ||
                dto == null || dto.id != jellyfinUser.id || policy == null
            ) {
                return
            }

            val target = PrewarmTarget(epoch, jellyfinUser.serverId, jellyfinUser.id, jellyfinUser.rowId, folderId)
            synchronized(prewarmLock) {
                if (prewarmTarget == target && prewarmJob?.isActive == true) return
                prewarmJob?.cancel()
                prewarmTarget = target
                prewarmJob =
                    scope.launch(WholphinDispatchers.IO) {
                        runPrewarm(epoch, jellyfinUser, policy, folderId)
                    }
            }
        }

        private suspend fun runPrewarm(
            epoch: Long,
            user: JellyfinUser,
            policy: UserPolicy,
            folderId: UUID,
        ) {
            suspend fun stillConfirmedAdult(): Boolean {
                currentCoroutineContext().ensureActive()
                if (serverRepository.sessionEpoch.value != epoch) return false
                val cur = serverRepository.currentUser ?: return false
                val curDto = serverRepository.currentUserDto ?: return false
                if (cur.id != user.id || cur.serverId != user.serverId || cur.rowId != user.rowId ||
                    cur.accessToken != user.accessToken
                ) {
                    return false
                }
                if (!isAdultProfile(cur, curDto.policy) || curDto.id != user.id || curDto.policy != policy) {
                    purgeIfRestricted(cur, curDto.policy)
                    return false
                }
                if (!adultSession()) {
                    purgeUser(user.serverId, user.id, user.rowId)
                    return false
                }
                return true
            }

            try {
                if (!stillConfirmedAdult()) return
                val hash = policyHashOrNull(policy) ?: return
                val key = MemoryKey(epoch, user.serverId, user.id, user.rowId, folderId, DEFAULT_USE_SERIES_FOR_PRIMARY)
                pruneStaleEpochs(epoch)

                var warmEntry =
                    memoryCache[key]?.takeIf {
                        it.policyHash == hash && freshMillis(it.savedAtMillis)
                    }
                if (warmEntry == null) {
                    val saved =
                        readCandidate(
                            user = user,
                            folderId = folderId,
                            policy = policy,
                            useSeriesForPrimary = DEFAULT_USE_SERIES_FOR_PRIMARY,
                            preview = false,
                            trace = null,
                        )
                    if (saved != null && saved.items.isNotEmpty() && stillConfirmedAdult()) {
                        val buckets = CollectionGroups.buckets(saved.items, PerfFeatures.collections)
                        val index = CollectionIndex.build(buckets, DEFAULT_USE_SERIES_FOR_PRIMARY, null)
                        val entry =
                            MemoryEntry(
                                index = index,
                                policyHash = hash,
                                savedAtMillis = saved.savedAt,
                                loadedAtNanos = nanoClock(),
                                fromDisk = true,
                                freshnessMark = HomeFreshness.mark(),
                            )
                        if (stillConfirmedAdult()) {
                            putMemoryLocked(key, entry)
                            warmEntry = entry
                            preloadPosters(index.cards)
                        }
                    }
                } else {
                    preloadPosters(warmEntry.index.cards)
                }

                // Never initiate background network refreshes in benchmark mode or when a snapshot is recent (<6h).
                if (PerfFeatures.benchmark) return
                val now = clock()
                val snapshotFreshForPrewarm =
                    warmEntry != null &&
                        (now - warmEntry.savedAtMillis) in 0 until PREWARM_REFRESH_AGE.inWholeMilliseconds
                if (snapshotFreshForPrewarm) return

                if (prewarmNetworkDelayMs > 0L) delay(prewarmNetworkDelayMs)
                if (!stillConfirmedAdult()) return

                // If the user opened Collections during the delay, memory already has a live copy.
                val latest = memoryCache[key]
                if (latest != null && !latest.fromDisk &&
                    (clock() - latest.savedAtMillis) in 0 until PREWARM_REFRESH_AGE.inWholeMilliseconds
                ) {
                    return
                }

                val slimRequest =
                    GetItemsRequest(
                        userId = user.id,
                        parentId = folderId,
                        includeItemTypes = listOf(BaseItemKind.BOX_SET),
                        recursive = false,
                        excludeItemIds = listOf(folderId),
                        sortBy = listOf(ItemSortBy.SORT_NAME),
                        sortOrder = listOf(SortOrder.ASCENDING),
                        fields = listOf(ItemFields.TAGS),
                        enableImageTypes = listOf(ImageType.PRIMARY),
                        imageTypeLimit = 1,
                        enableUserData = false,
                        enableTotalRecordCount = false,
                    )
                val received = GetItemsRequestHandler.execute(api, slimRequest).content.items
                if (!stillConfirmedAdult()) return
                val directFolderFallback =
                    received.any { it.type == BaseItemKind.COLLECTION_FOLDER } &&
                        received.none { it.type == BaseItemKind.BOX_SET }
                val rawItems =
                    if (directFolderFallback) {
                        GetItemsRequestHandler.execute(api, slimRequest.copy(includeItemTypes = null)).content.items
                    } else {
                        received
                    }.filter { it.type == BaseItemKind.BOX_SET }
                if (!stillConfirmedAdult() || rawItems.isEmpty()) return

                val buckets = CollectionGroups.buckets(rawItems, PerfFeatures.collections)
                val prior = memoryCache[key]?.index ?: warmEntry?.index
                val index = CollectionIndex.build(buckets, DEFAULT_USE_SERIES_FOR_PRIMARY, prior, deferredDelete = true)
                val savedAt = clock()
                if (!stillConfirmedAdult()) return

                val entry =
                    MemoryEntry(
                        index = index,
                        policyHash = hash,
                        savedAtMillis = savedAt,
                        loadedAtNanos = nanoClock(),
                        fromDisk = false,
                        freshnessMark = HomeFreshness.mark(),
                    )
                putMemoryLocked(key, entry)
                writeSnapshot(
                    user = user,
                    folderId = folderId,
                    policy = policy,
                    index = index,
                    useSeriesForPrimary = DEFAULT_USE_SERIES_FOR_PRIMARY,
                    savedAt = savedAt,
                ) {
                    serverRepository.sessionEpoch.value == epoch &&
                        serverRepository.currentUser?.let {
                            it.id == user.id && it.serverId == user.serverId && it.rowId == user.rowId &&
                                it.accessToken == user.accessToken && it.policyState == PolicyState.ADULT &&
                                it.maxParentalRating == null
                        } == true &&
                        serverRepository.currentUserDto?.let { it.id == user.id && it.policy == policy } == true
                }
                preloadPosters(index.cards)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                if (isAuthOrNotFound(ex) || ex.isStaleSession()) {
                    purgeUser(user.serverId, user.id, user.rowId)
                } else {
                    Timber.d(ex, "Collections prewarm skipped")
                }
            }
        }

        /** Look up an already-decoded adult [CollectionIndex] from the shared session memory cache. */
        internal suspend fun getMemory(
            epoch: Long,
            user: JellyfinUser,
            folderId: UUID,
            policy: UserPolicy?,
            useSeriesForPrimary: Boolean,
        ): MemoryEntry? {
            if (!PerfFeatures.collections) return null
            if (!isAdultProfile(user, policy)) {
                purgeIfRestricted(user, policy)
                return null
            }
            if (!adultSession()) {
                purgeUser(user.serverId, user.id, user.rowId)
                return null
            }
            pruneStaleEpochs(epoch)
            val key = MemoryKey(epoch, user.serverId, user.id, user.rowId, folderId, useSeriesForPrimary)
            val entry = memoryCache[key] ?: return null
            val expectedHash = policyHashOrNull(policy!!) ?: return null
            if (entry.policyHash != expectedHash || !freshMillis(entry.savedAtMillis)) {
                memoryCache.remove(key, entry)
                return null
            }
            return entry
        }

        /** Store a verified adult [CollectionIndex] in the shared session memory cache. */
        internal suspend fun putMemory(
            epoch: Long,
            user: JellyfinUser,
            folderId: UUID,
            policy: UserPolicy?,
            useSeriesForPrimary: Boolean,
            index: CollectionIndex,
            fromDisk: Boolean,
            savedAtMillis: Long = clock(),
        ) {
            if (!PerfFeatures.collections || index.cards.isEmpty()) return
            if (!isAdultProfile(user, policy)) {
                purgeIfRestricted(user, policy)
                return
            }
            if (!adultSession()) {
                purgeUser(user.serverId, user.id, user.rowId)
                return
            }
            val hash = policyHashOrNull(policy!!) ?: return
            pruneStaleEpochs(epoch)
            val key = MemoryKey(epoch, user.serverId, user.id, user.rowId, folderId, useSeriesForPrimary)
            val entry =
                MemoryEntry(
                    index = index,
                    policyHash = hash,
                    savedAtMillis = savedAtMillis,
                    loadedAtNanos = nanoClock(),
                    fromDisk = fromDisk,
                    freshnessMark = HomeFreshness.mark(),
                )
            putMemoryLocked(key, entry)
        }

        private fun putMemoryLocked(
            key: MemoryKey,
            entry: MemoryEntry,
        ) {
            if (memoryCache.size >= MAX_MEMORY_ENTRIES && !memoryCache.containsKey(key)) {
                memoryCache.keys.firstOrNull { it.epoch != key.epoch || it != key }?.let { memoryCache.remove(it) }
            }
            memoryCache[key] = entry
        }

        private fun pruneStaleEpochs(currentEpoch: Long) {
            for (key in memoryCache.keys) {
                if (key.epoch != currentEpoch) memoryCache.remove(key)
            }
        }

        internal fun evictMemory(
            serverId: UUID,
            userId: UUID,
            profileRowId: Int? = null,
        ) {
            for (key in memoryCache.keys) {
                if (key.serverId == serverId && key.userId == userId &&
                    (profileRowId == null || key.profileRowId == profileRowId)
                ) {
                    memoryCache.remove(key)
                }
            }
        }

        internal fun evictMemoryForFolder(
            serverId: UUID,
            userId: UUID,
            profileRowId: Int,
            folderId: UUID,
        ) {
            for (key in memoryCache.keys) {
                if (key.serverId == serverId && key.userId == userId &&
                    key.profileRowId == profileRowId && key.folderId == folderId
                ) {
                    memoryCache.remove(key)
                }
            }
        }

        /**
         * Reads and validates the full saved snapshot for [user] and [folderId], returning null if absent,
         * corrupt, expired, mismatched, or if the active session is not a confirmed adult.
         */
        suspend fun read(
            user: JellyfinUser,
            folderId: UUID,
            policy: UserPolicy?,
            useSeriesForPrimary: Boolean,
            trace: Long? = PerfTrace.token(),
        ): Saved? {
            if (!PerfFeatures.collections) return null
            if (!isAdultProfile(user, policy)) {
                purgeIfRestricted(user, policy)
                return null
            }
            if (!adultSession()) {
                purgeUser(user.serverId, user.id, user.rowId)
                return null
            }
            return readCandidate(user, folderId, policy, useSeriesForPrimary, preview = false, trace = trace)
        }

        /** Low-level verified read (used by [read], [prewarmAfterHome], and preview tests). */
        internal fun readCandidate(
            user: JellyfinUser,
            folderId: UUID,
            policy: UserPolicy?,
            useSeriesForPrimary: Boolean,
            preview: Boolean = false,
            trace: Long? = PerfTrace.token(),
        ): Saved? {
            if (!isAdultProfile(user, policy) || policy == null) return null
            val revision = currentRevision()
            val file = file(context, user.serverId, user.id, user.rowId, folderId)
            val modified = file.lastModified()
            val length = file.length()

            fun discardInvalid() {
                synchronized(fileLock) {
                    if (revision == fileRevision && file.lastModified() == modified && file.length() == length && file.delete()) {
                        fileRevision++
                    }
                }
            }
            return try {
                PerfTrace.stage("collections_cache_start", trace)
                if (!file.exists()) {
                    PerfTrace.stage("collections_cache_absent", trace)
                    return null
                }
                if (length <= 0L || length > MAX_FILE_BYTES) {
                    discardInvalid()
                    return null
                }
                val bytes = file.readBytes()
                PerfTrace.stage("collections_cache_read", trace)
                val saved = decode(bytes, preview)
                saved.readRevision = revision
                saved.deferredTail?.discardCorrupt = ::discardInvalid
                PerfTrace.stage("collections_cache_decoded", trace)
                if (!freshMillis(saved.savedAt)) {
                    PerfTrace.stage("collections_cache_expired", trace)
                    discardInvalid()
                    return null
                }
                saved.takeIf { matches(it, user, folderId, policy, useSeriesForPrimary) }
            } catch (ex: Exception) {
                PerfTrace.stage("collections_cache_corrupt", trace)
                Timber.w(ex, "Couldn't read saved Collections")
                discardInvalid()
                null
            }
        }

        /** Finish decoding the deferred tail once for a preview read. */
        internal fun remainingItems(
            preview: Saved,
            user: JellyfinUser,
            folderId: UUID,
            policy: UserPolicy?,
            useSeriesForPrimary: Boolean,
        ): List<BaseItemDto>? {
            val deferred = synchronized(preview) { preview.deferredTail.also { preview.deferredTail = null } } ?: return null
            if (!matches(preview, user, folderId, policy, useSeriesForPrimary)) return null
            return try {
                val tail = deferred.decode()
                (preview.items + tail).takeIf { matches(preview, user, folderId, policy, useSeriesForPrimary) }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                deferred.discardCorrupt?.invoke()
                Timber.w(ex, "Unable to read remaining saved Collections")
                null
            }
        }

        private fun matches(
            saved: Saved,
            user: JellyfinUser,
            folderId: UUID,
            policy: UserPolicy?,
            useSeriesForPrimary: Boolean,
        ): Boolean {
            if (policy == null || !isAdultProfile(user, policy)) return false
            val expectedHash = policyHashOrNull(policy) ?: return false
            return saved.serverId == user.serverId.toString() &&
                saved.userId == user.id.toString() &&
                saved.profileRowId == user.rowId &&
                saved.folderId == folderId.toString() &&
                saved.policyHash == expectedHash &&
                saved.versionCode == BuildConfig.VERSION_CODE &&
                saved.displayOrderVersion == DISPLAY_ORDER_VERSION &&
                saved.useSeriesForPrimary == useSeriesForPrimary &&
                freshMillis(saved.savedAt) &&
                isCurrentCopy(saved)
        }

        internal fun isCurrentCopy(saved: Saved): Boolean = saved.readRevision?.let { it == currentRevision() } ?: true

        private fun freshMillis(savedAt: Long): Boolean {
            val now = clock()
            return savedAt in (now - MAX_AGE.inWholeMilliseconds)..now
        }

        /**
         * Persists [index] as a partitioned `WPC1` snapshot for a confirmed adult profile.
         * Serialised with [purgeUser] and [purgeServer]; [stillValid] is checked inside [fileLock].
         */
        internal suspend fun write(
            user: JellyfinUser,
            folderId: UUID,
            policy: UserPolicy?,
            index: CollectionIndex,
            useSeriesForPrimary: Boolean,
            stillValid: () -> Boolean,
        ) {
            if (!PerfFeatures.collections || index.cards.isEmpty()) return
            if (!isAdultProfile(user, policy) || policy == null) {
                purgeIfRestricted(user, policy)
                return
            }
            if (!adultSession()) {
                purgeUser(user.serverId, user.id, user.rowId)
                return
            }
            writeSnapshot(user, folderId, policy, index, useSeriesForPrimary, clock(), stillValid)
        }

        private fun writeSnapshot(
            user: JellyfinUser,
            folderId: UUID,
            policy: UserPolicy,
            index: CollectionIndex,
            useSeriesForPrimary: Boolean,
            savedAt: Long,
            stillValid: () -> Boolean,
        ) {
            val hash = policyHashOrNull(policy) ?: return
            val saved =
                Saved(
                    serverId = user.serverId.toString(),
                    userId = user.id.toString(),
                    profileRowId = user.rowId,
                    folderId = folderId.toString(),
                    policyHash = hash,
                    versionCode = BuildConfig.VERSION_CODE,
                    displayOrderVersion = DISPLAY_ORDER_VERSION,
                    useSeriesForPrimary = useSeriesForPrimary,
                    savedAt = savedAt,
                    collectionGroups = index.titles,
                    items = index.cards.take(MAX_ITEMS).map { slimDto(it.data) },
                )
            writeRaw(saved, stillValid)
        }

        /** Low-level atomic write guarded by [fileLock]. */
        internal fun writeRaw(
            saved: Saved,
            stillValid: () -> Boolean,
        ) = synchronized(fileLock) {
            if (!stillValid()) return@synchronized
            fileRevision++
            val file =
                file(
                    context = context,
                    serverId = UUID.fromString(saved.serverId),
                    userId = UUID.fromString(saved.userId),
                    profileRowId = saved.profileRowId,
                    folderId = UUID.fromString(saved.folderId),
                )
            try {
                val bytes = encode(saved)
                val size = bytes.size
                if (size > MAX_FILE_BYTES) {
                    Timber.w("Collections snapshot is too big to save (%d bytes)", size)
                    file.delete()
                    return@synchronized
                }
                val temp = File(file.apply { parentFile?.mkdirs() }.parentFile, file.name + ".tmp")
                temp.writeBytes(bytes)
                if (!temp.renameTo(file)) temp.delete()
                trim(context, clock())
            } catch (ex: Exception) {
                Timber.w(ex, "Couldn't save Collections")
                file.delete()
            }
        }

        /** Removes the snapshot for one specific folder (both memory and disk). */
        fun delete(
            serverId: UUID,
            userId: UUID,
            profileRowId: Int,
            folderId: UUID,
        ) {
            evictMemoryForFolder(serverId, userId, profileRowId, folderId)
            runCatching {
                synchronized(fileLock) {
                    fileRevision++
                    file(context, serverId, userId, profileRowId, folderId).delete()
                }
            }.onFailure { Timber.w(it, "Couldn't remove saved Collections folder") }
        }

        /** Removes all saved Collections snapshots (memory + disk) for [userId] on [serverId]. */
        fun purgeUser(
            serverId: UUID,
            userId: UUID,
            profileRowId: Int? = null,
        ) {
            evictMemory(serverId, userId, profileRowId)
            synchronized(prewarmLock) {
                if (prewarmTarget?.let {
                        it.serverId == serverId && it.userId == userId &&
                            (profileRowId == null || it.profileRowId == profileRowId)
                    } == true
                ) {
                    prewarmJob?.cancel()
                    prewarmJob = null
                    prewarmTarget = null
                }
            }
            purgeUser(context, serverId, userId, profileRowId)
        }

        /** Removes all saved Collections snapshots (memory + disk) for [serverId]. */
        fun purgeServer(serverId: UUID) {
            for (key in memoryCache.keys) {
                if (key.serverId == serverId) memoryCache.remove(key)
            }
            synchronized(prewarmLock) {
                if (prewarmTarget?.serverId == serverId) {
                    prewarmJob?.cancel()
                    prewarmJob = null
                    prewarmTarget = null
                }
            }
            purgeServer(context, serverId)
        }

        /**
         * Preload the first [PRELOAD_POSTER_COUNT] opening Collection posters into Coil's memory cache
         * at the exact card width/height used by the 6-column Collections grid.
         */
        private fun preloadPosters(cards: List<BaseItem>) {
            if (cards.isEmpty()) return
            runCatching {
                val widthPx = resolvePosterWidthPx()
                if (widthPx <= 0) return
                val heightPx = (widthPx / AspectRatios.TALL).roundToInt()
                if (heightPx <= 0) return
                val loader = SingletonImageLoader.get(context)
                for (card in cards.take(PRELOAD_POSTER_COUNT)) {
                    val url = imageUrlService.getItemImageUrl(card, ImageType.PRIMARY, fillWidth = widthPx) ?: continue
                    val request =
                        ImageRequest
                            .Builder(context)
                            .data(url)
                            .size(widthPx, heightPx)
                            .build()
                    loader.enqueue(request)
                }
            }.onFailure { Timber.v(it, "Collections poster preload skipped") }
        }

        private fun resolvePosterWidthPx(): Int {
            val recorded = observedCardWidthPx.get()
            if (recorded > 0) return recorded
            val metrics = context.resources?.displayMetrics ?: return 0
            val screenWidth = metrics.widthPixels
            if (screenWidth <= 0) return 0
            val neon = AppTheme.isNeon
            val collapsedWidth = context.dp(if (neon) 72 else 64)
            val marginStart = collapsedWidth + context.dp(if (neon) 24 else 8)
            val marginEnd = context.dp(if (neon) 8 else 16)
            val pageWidth = screenWidth - marginStart - marginEnd
            val alphabetReserved =
                runCatching { AlphabetPickerView.reservedWidthPx(context).roundToInt() }
                    .getOrElse { context.dp(18) }
            val gridWidth = pageWidth - context.dp(16) - alphabetReserved
            val spacingPx = context.dp(if (neon) ApprovedHomeLayout.CARD_SPACING_DP else 14)
            return ((gridWidth - spacingPx * (DEFAULT_COLUMNS - 1)) / DEFAULT_COLUMNS).coerceAtLeast(0)
        }

        companion object {
            private val json = Json { ignoreUnknownKeys = true }

            // Binary prefix: 4-byte magic ("WPC1"), 4-byte CRC32 over [8..end), 4-byte splitOffset.
            internal const val MAGIC = 0x57504331 // WPC1
            private const val PREFIX_BYTES = 12

            /** Bump whenever CollectionDisplayOrder / CollectionGroups ordering changes. */
            const val DISPLAY_ORDER_VERSION = 2

            const val OPENING_CARDS = 28
            private const val MAX_OPENING_CARDS = 48
            const val MAX_ITEMS = 5_000
            private const val MAX_GROUPS = 256
            const val MAX_FILE_BYTES = 2 * 1024 * 1024
            const val MAX_FILES = 16
            private const val MAX_MEMORY_ENTRIES = 4
            private const val PRELOAD_POSTER_COUNT = 16
            private const val DEFAULT_COLUMNS = 6
            private const val DEFAULT_USE_SERIES_FOR_PRIMARY = true
            private const val DEFAULT_PREWARM_NETWORK_DELAY_MS = 1_500L

            val MAX_AGE = 3.days
            val PREWARM_REFRESH_AGE = 6.hours

            private val fileLock = Any()
            private var fileRevision = 0L

            private fun currentRevision(): Long = synchronized(fileLock) { fileRevision }

            private fun checksum(bytes: ByteArray): Int = CRC32().apply { update(bytes, 8, bytes.size - 8) }.value.toInt()

            private fun isAuthOrNotFound(ex: Throwable): Boolean =
                generateSequence(ex) { it.cause }.take(8).any {
                    it is InvalidStatusException && (it.status == 401 || it.status == 403 || it.status == 404)
                }

            private fun firstGroupTag(dto: BaseItemDto): String? =
                dto.tags
                    ?.firstOrNull { it.startsWith(CollectionGroups.TAG_PREFIX) && it.length > CollectionGroups.TAG_PREFIX.length }
                    ?.removePrefix(CollectionGroups.TAG_PREFIX)

            /** Strip bulky overview/sortName and never persist server delete permissions to disk. */
            internal fun slimDto(dto: BaseItemDto): BaseItemDto =
                if (dto.overview == null && dto.sortName == null && dto.canDelete == null) {
                    dto
                } else {
                    dto.copy(overview = null, sortName = null, canDelete = null)
                }

            /** SHA-256 digest of the serialized [UserPolicy] so any server policy change invalidates disk snapshots. */
            fun policyHash(policy: UserPolicy): String {
                val digest = MessageDigest.getInstance("SHA-256")
                digest.update(json.encodeToString(policy).encodeToByteArray())
                return digest.digest().toHexString()
            }

            /** Fail-closed wrapper around [policyHash] in case policy serialization cannot be completed. */
            private fun policyHashOrNull(policy: UserPolicy): String? = runCatching { policyHash(policy) }.getOrNull()

            internal fun encode(saved: Saved): ByteArray {
                require(saved.items.size <= MAX_ITEMS && saved.collectionGroups.size <= MAX_GROUPS)
                val slimItems = saved.items.map(::slimDto)
                val firstGroupCount = slimItems.takeWhile { firstGroupTag(it) == CollectionGroups.firstGroup }.size
                val split =
                    if (firstGroupCount in 1..MAX_OPENING_CARDS) {
                        firstGroupCount
                    } else {
                        minOf(OPENING_CARDS, slimItems.size)
                    }
                val openingItems = slimItems.take(split)
                val tailItems = slimItems.drop(split)
                val header = Header(saved.copy(items = openingItems), totalCount = slimItems.size)
                val firstBytes = json.encodeToString(header).encodeToByteArray()
                val tailBytes = if (tailItems.isEmpty()) byteArrayOf() else json.encodeToString(tailItems).encodeToByteArray()
                val offset = PREFIX_BYTES + firstBytes.size
                val buffer = ByteBuffer.allocate(offset + tailBytes.size)
                buffer
                    .putInt(MAGIC)
                    .putInt(0)
                    .putInt(offset)
                    .put(firstBytes)
                    .put(tailBytes)
                buffer.putInt(4, checksum(buffer.array()))
                return buffer.array()
            }

            internal fun decode(
                bytes: ByteArray,
                preview: Boolean,
            ): Saved {
                require(bytes.size in (PREFIX_BYTES + 2)..MAX_FILE_BYTES)
                val buffer = ByteBuffer.wrap(bytes)
                require(buffer.int == MAGIC)
                val expectedCrc = buffer.int
                val offset = buffer.int
                require(offset in (PREFIX_BYTES + 1)..bytes.size && checksum(bytes) == expectedCrc)
                val header = json.decodeFromString<Header>(bytes.decodeToString(PREFIX_BYTES, offset))
                val opening = header.opening
                require(opening.items.size <= MAX_ITEMS && header.totalCount in opening.items.size..MAX_ITEMS)
                require(opening.collectionGroups.size <= MAX_GROUPS)
                val remaining = header.totalCount - opening.items.size
                require((remaining == 0) == (offset == bytes.size))
                if (remaining == 0) return opening
                val deferred = DeferredTail(bytes, offset, remaining)
                if (!preview) return opening.copy(items = opening.items + deferred.decode())
                return opening.also { it.deferredTail = deferred }
            }

            private fun dir(context: Context) = File(context.cacheDir, "saved-collections")

            private fun file(
                context: Context,
                serverId: UUID,
                userId: UUID,
                profileRowId: Int,
                folderId: UUID,
            ) = File(dir(context), "${serverId}_${userId}_${profileRowId}_$folderId.wpc")

            fun purgeUser(
                context: Context,
                serverId: UUID,
                userId: UUID,
                profileRowId: Int? = null,
            ) {
                runCatching {
                    val prefix =
                        if (profileRowId != null) {
                            "${serverId}_${userId}_${profileRowId}_"
                        } else {
                            "${serverId}_${userId}_"
                        }
                    synchronized(fileLock) {
                        fileRevision++
                        dir(context)
                            .listFiles { file -> file.name.startsWith(prefix) }
                            ?.forEach { it.delete() }
                    }
                }.onFailure { Timber.w(it, "Couldn't remove saved Collections for user") }
            }

            fun purgeServer(
                context: Context,
                serverId: UUID,
            ) {
                runCatching {
                    synchronized(fileLock) {
                        fileRevision++
                        dir(context)
                            .listFiles { file -> file.name.startsWith("${serverId}_") }
                            ?.forEach { it.delete() }
                    }
                }.onFailure { Timber.w(it, "Couldn't remove saved Collections for server") }
            }

            internal fun trim(
                context: Context,
                now: Long,
            ) {
                val files = dir(context).listFiles { file -> file.name.endsWith(".wpc") }?.toList() ?: return
                val (expired, kept) = files.partition { now - it.lastModified() > MAX_AGE.inWholeMilliseconds }
                expired.forEach { it.delete() }
                kept.sortedByDescending { it.lastModified() }.drop(MAX_FILES).forEach { it.delete() }
            }
        }
    }
