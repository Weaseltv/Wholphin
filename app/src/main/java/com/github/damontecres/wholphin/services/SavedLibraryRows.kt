package com.github.damontecres.wholphin.services

import android.content.Context
import coil3.imageLoader
import coil3.request.ImageRequest
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.CurrentUser
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.ApprovedHomeLayout
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.HomeRowViewOptions
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.preferences.HomePagePreferences
import com.github.damontecres.wholphin.ui.components.RecommendedRow
import com.github.damontecres.wholphin.ui.components.isKidOrUnknown
import com.github.damontecres.wholphin.ui.components.recommendedMovieRows
import com.github.damontecres.wholphin.ui.components.recommendedTvShowRows
import com.github.damontecres.wholphin.ui.main.settings.Library
import com.github.damontecres.wholphin.ui.toBaseItems
import com.github.damontecres.wholphin.ui.util.ResStringProvider
import com.github.damontecres.wholphin.ui.util.StringProvider
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import com.github.damontecres.wholphin.util.RequestPager
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.api.UserPolicy
import timber.log.Timber
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

/**
 * Adult-only CRC32-checksummed disk cache for each library's Recommended rows (Movies, TV Shows,
 * Stand Up Comedy, Sports), mirroring [SavedHome]'s security model:
 *
 * - Strictly adults only: [PolicyState.ADULT], `maxParentalRating == null`, [SavedHome.permitsSnapshot],
 *   and [KidContentGuard.currentPolicy] == null. Never read or written for kid or unknown profiles.
 * - Keyed by serverId, userId, profileRowId, parentId, policyHash, versionCode, maxItemsPerRow,
 *   and enableRewatchingNextUp.
 * - 3-day TTL, max 300 KB per library file, purged on user/server removal or kid session.
 */
@Singleton
class SavedLibraryRows
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val api: ApiClient,
        private val serverRepository: ServerRepository,
        private val kidContentGuard: KidContentGuard,
        private val rowsMemory: RecommendedRowsMemory,
        private val imageUrlService: ImageUrlService,
    ) {
        @Serializable
        data class Saved(
            val serverId: String,
            val userId: String,
            val profileRowId: Int,
            val parentId: String,
            val policyHash: String,
            val versionCode: Int,
            val maxItemsPerRow: Int,
            val enableRewatchingNextUp: Boolean,
            val mainLibraryRows: Boolean,
            val savedAt: Long,
            val rows: List<SavedRow>,
        )

        @Serializable
        data class SavedRow(
            val title: StringProvider,
            val items: List<BaseItem>,
            val viewOptions: HomeRowViewOptions,
            val showViewMore: Boolean,
            val pending: Boolean = false,
        ) {
            fun toRow(): HomeRowLoadingState =
                if (pending) {
                    HomeRowLoadingState.Loading(title)
                } else {
                    HomeRowLoadingState.Success(
                        title = title,
                        items = items,
                        viewOptions = viewOptions,
                        showViewMore = showViewMore,
                    )
                }
        }

        /** Exposed for tests */
        internal var clock: () -> Long = System::currentTimeMillis

        private suspend fun isAdultSession(
            user: JellyfinUser?,
            policy: UserPolicy?,
        ): Boolean {
            if (!PerfFeatures.navigation || user == null) return false
            if (isKidOrUnknown(user) || user.policyState != PolicyState.ADULT || user.maxParentalRating != null) {
                return false
            }
            if (!SavedHome.permitsSnapshot(policy)) return false
            return kidContentGuard.currentPolicy() == null
        }

        /**
         * Reads the saved Recommended rows for [parentId] if the current session is a verified adult
         * profile matching every key boundary and CRC32 check.
         */
        suspend fun read(
            user: JellyfinUser,
            policy: UserPolicy?,
            parentId: UUID,
            maxItemsPerRow: Int,
            enableRewatchingNextUp: Boolean,
        ): Saved? {
            if (!isAdultSession(user, policy)) {
                if (isKidOrUnknown(user) || user.maxParentalRating != null || policy?.maxParentalRating != null) {
                    purgeUser(user.serverId, user.id)
                }
                return null
            }
            val expectedPolicyHash = policyHash(policy)
            val file = file(context, user.serverId, user.id, parentId)
            return try {
                val bytes =
                    synchronized(fileLock) {
                        if (!file.exists()) return null
                        if (file.length() !in (PREFIX_BYTES + 1L)..MAX_FILE_BYTES) {
                            file.delete()
                            return null
                        }
                        file.readBytes()
                    }
                val saved = decode(bytes)
                val now = clock()
                if (saved.savedAt !in (now - MAX_AGE.inWholeMilliseconds)..now) {
                    delete(user.serverId, user.id, parentId)
                    return null
                }
                saved.takeIf {
                    it.serverId == user.serverId.toString() &&
                        it.userId == user.id.toString() &&
                        it.profileRowId == user.rowId &&
                        it.parentId == parentId.toString() &&
                        it.policyHash == expectedPolicyHash &&
                        it.versionCode == BuildConfig.VERSION_CODE &&
                        it.maxItemsPerRow == maxItemsPerRow &&
                        it.enableRewatchingNextUp == enableRewatchingNextUp &&
                        it.rows.any { row -> !row.pending && row.items.isNotEmpty() }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Couldn't read saved library rows for %s", parentId)
                delete(user.serverId, user.id, parentId)
                null
            }
        }

        /**
         * Saves successful non-pager Recommended rows for [parentId] for a verified adult session.
         * Trims trailing lower-priority rows if needed so the file stays within [MAX_FILE_BYTES].
         */
        suspend fun save(
            user: JellyfinUser,
            policy: UserPolicy?,
            parentId: UUID,
            maxItemsPerRow: Int,
            enableRewatchingNextUp: Boolean,
            mainLibraryRows: Boolean,
            rows: List<HomeRowLoadingState>,
            stillValid: () -> Boolean,
        ) {
            if (!isAdultSession(user, policy)) return
            val converted = rowsToSave(rows) ?: return
            val expectedPolicyHash = policyHash(policy)
            val now = clock()
            val encoded =
                encodeBounded(
                    Saved(
                        serverId = user.serverId.toString(),
                        userId = user.id.toString(),
                        profileRowId = user.rowId,
                        parentId = parentId.toString(),
                        policyHash = expectedPolicyHash,
                        versionCode = BuildConfig.VERSION_CODE,
                        maxItemsPerRow = maxItemsPerRow,
                        enableRewatchingNextUp = enableRewatchingNextUp,
                        mainLibraryRows = mainLibraryRows,
                        savedAt = now,
                        rows = converted,
                    ),
                ) ?: return

            synchronized(fileLock) {
                if (!stillValid()) return@synchronized
                val target = file(context, user.serverId, user.id, parentId)
                try {
                    target.parentFile?.mkdirs()
                    val temp = File(target.parentFile, target.name + ".tmp")
                    temp.writeBytes(encoded)
                    if (!temp.renameTo(target)) temp.delete()
                    trim(context, now)
                } catch (ex: Exception) {
                    Timber.w(ex, "Couldn't save library rows for %s", parentId)
                    target.delete()
                }
            }
        }

        fun delete(
            serverId: UUID,
            userId: UUID,
            parentId: UUID,
        ) {
            runCatching {
                synchronized(fileLock) {
                    file(context, serverId, userId, parentId).delete()
                }
            }.onFailure { Timber.w(it, "Couldn't delete saved library rows") }
        }

        fun purgeUser(
            serverId: UUID,
            userId: UUID,
        ) = purgeUser(context, serverId, userId)

        /**
         * After Home settles on a verified adult non-benchmark session:
         * 1. Warms Movies, TV Shows, Stand Up Comedy, and Sports from disk into [RecommendedRowsMemory]
         *    (zero network) and preloads the first 6 row-0 posters of main libraries into Coil.
         * 2. For Movies & TV Shows missing or stale on disk, staggers a light `Semaphore(2)` prefetch
         *    of only their 2 core rows (`recently_released` + `recently_added`), stores verified
         *    entries in [RecommendedRowsMemory] + disk, and preloads row-0 posters into Coil.
         */
        fun prewarmAfterHome(
            scope: CoroutineScope,
            currentUser: CurrentUser,
            userDto: UserDto,
            owner: HomeSettingsOwner?,
            libraries: List<Library>,
            prefs: HomePagePreferences,
        ): Job? {
            if (!PerfFeatures.navigation || PerfFeatures.benchmark || PerfTrace.controlServiceCache) return null
            val user = currentUser.user
            val policy = userDto.policy
            if (owner == null || owner.kid || owner.userId != user.id || userDto.id != user.id ||
                isKidOrUnknown(user) || user.policyState != PolicyState.ADULT || user.maxParentalRating != null ||
                user.accessToken.isNullOrBlank() || !SavedHome.permitsSnapshot(policy)
            ) {
                return null
            }
            val targets =
                libraries.filter {
                    it.collectionType == CollectionType.MOVIES || it.collectionType == CollectionType.TVSHOWS
                }
            if (targets.isEmpty()) return null

            fun stillCurrent(): Boolean {
                val nowUser = serverRepository.currentUser
                val nowDto = serverRepository.currentUserDto
                return serverRepository.sessionEpoch.value == owner.epoch &&
                    nowUser != null &&
                    nowUser.serverId == user.serverId &&
                    nowUser.id == user.id &&
                    nowUser.rowId == user.rowId &&
                    nowUser.policyState == PolicyState.ADULT &&
                    nowUser.maxParentalRating == null &&
                    nowDto != null &&
                    nowDto.id == user.id &&
                    nowDto.policy == policy
            }

            return scope.launch(WholphinDispatchers.IO) {
                try {
                    if (!stillCurrent() || kidContentGuard.currentPolicy() != null) return@launch
                    val limit = prefs.maxItemsPerRow
                    val enableRewatching = prefs.enableRewatchingNextUp
                    val toPrefetch = mutableListOf<Pair<Library, String>>()

                    // Phase 1: Warm all 4 libraries from disk into RAM (0 network RTT)
                    for (library in targets) {
                        if (!stillCurrent()) return@launch
                        val suggestionsType =
                            if (library.collectionType == CollectionType.MOVIES) BaseItemKind.MOVIE else BaseItemKind.SERIES
                        val memKey =
                            memoryKeyFor(
                                epoch = owner.epoch,
                                serverId = currentUser.server.id,
                                userId = user.id,
                                parentId = library.itemId,
                                suggestionsType = suggestionsType,
                                maxItemsPerRow = limit,
                                enableRewatchingNextUp = enableRewatching,
                            )
                        val existing = rowsMemory.get(memKey)
                        val isMain = BuildConfig.FLAVOR == "weaselfin" && WeaselHomeRows.isMainLibrary(library.name, library.collectionType)
                        if (existing != null) {
                            if (isMain) preloadFirstRowPosters(existing.rows)
                            continue
                        }
                        val disk = read(user, policy, library.itemId, limit, enableRewatching)
                        if (disk != null && stillCurrent()) {
                            val restoredRows = disk.rows.map { it.toRow() }
                            rowsMemory.putIfAbsent(
                                memKey,
                                RecommendedRowsMemory.Page(
                                    rows = restoredRows,
                                    mainLibraryRows = disk.mainLibraryRows,
                                    verified = emptyMap(),
                                ),
                            )
                            if (isMain) preloadFirstRowPosters(restoredRows)
                            val ageMs = clock() - disk.savedAt
                            if (isMain && ageMs !in 0L until PREFETCH_FRESH_DISK.inWholeMilliseconds) {
                                toPrefetch += library to memKey
                            }
                        } else if (isMain) {
                            toPrefetch += library to memKey
                        }
                    }

                    if (toPrefetch.isEmpty() || !stillCurrent()) return@launch
                    // Yield briefly so any immediate post-Home user action gets full bandwidth.
                    delay(PREFETCH_STAGGER_MS)
                    if (!stillCurrent() || kidContentGuard.currentPolicy() != null) return@launch

                    // Phase 2: Staggered core-row prefetch (recently_released + recently_added) for Movies & TV Shows
                    val permits = Semaphore(2)
                    val viewOptions = HomeRowViewOptions()
                    for ((library, memKey) in toPrefetch) {
                        if (!stillCurrent()) return@launch
                        // Skip if the user already opened this library and verified it live
                        val currentPage = rowsMemory.get(memKey)
                        val nowNanos = rowsMemory.nanoTime()
                        val changes = HomeFreshness.mark()
                        if (currentPage != null && currentPage.reusable(0, nowNanos, changes) &&
                            currentPage.reusable(1, nowNanos, changes)
                        ) {
                            continue
                        }
                        val coreRows =
                            (
                                if (library.collectionType == CollectionType.MOVIES) {
                                    recommendedMovieRows(library.itemId)
                                } else {
                                    recommendedTvShowRows(library.itemId, enableRewatching)
                                }
                            ).filter { it.title in CORE_PREFETCH_TITLES }
                        if (coreRows.isEmpty()) continue
                        val startedNanos = rowsMemory.nanoTime()
                        val startedChanges = HomeFreshness.mark()
                        val fetched =
                            coroutineScope {
                                coreRows
                                    .map { row ->
                                        async {
                                            permits.withPermit {
                                                if (!stillCurrent()) return@withPermit null
                                                fetchCoreRow(row, limit, viewOptions)
                                            }
                                        }
                                    }.awaitAll()
                            }
                        if (!stillCurrent()) return@launch
                        val verified = mutableMapOf<Int, RecommendedRowsMemory.VerifiedRow>()
                        val built =
                            coreRows.mapIndexed { index, row ->
                                val loaded = fetched[index]
                                if (loaded != null) {
                                    verified[index] = RecommendedRowsMemory.VerifiedRow(startedNanos, startedChanges)
                                    loaded
                                } else {
                                    HomeRowLoadingState.Loading(ResStringProvider(row.title))
                                }
                            } + HomeRowLoadingState.Loading(ResStringProvider(R.string.suggestions))
                        if (verified.isNotEmpty() && built.any { it is HomeRowLoadingState.Success && it.items.isNotEmpty() }) {
                            val latestMem = rowsMemory.get(memKey)
                            // Never overwrite a page that the user already opened and verified live with more rows.
                            if (latestMem == null || latestMem.verified.isEmpty()) {
                                rowsMemory.put(
                                    memKey,
                                    RecommendedRowsMemory.Page(
                                        rows = built,
                                        mainLibraryRows = true,
                                        verified = verified,
                                    ),
                                )
                            }
                            preloadFirstRowPosters(built)
                            save(
                                user = user,
                                policy = policy,
                                parentId = library.itemId,
                                maxItemsPerRow = limit,
                                enableRewatchingNextUp = enableRewatching,
                                mainLibraryRows = true,
                                rows = built,
                                stillValid = ::stillCurrent,
                            )
                        }
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.w(ex, "Library rows prewarm skipped")
                }
            }
        }

        private suspend fun <T> fetchCoreRow(
            row: RecommendedRow<T>,
            limit: Int,
            viewOptions: HomeRowViewOptions,
        ): HomeRowLoadingState.Success? =
            try {
                val request = row.handler.prepare(row.request, 0, limit, false)
                val items = row.handler.execute(api, request).toBaseItems(api, true)
                HomeRowLoadingState.Success(
                    title = ResStringProvider(row.title),
                    items = items,
                    viewOptions = viewOptions,
                    showViewMore = items.size >= limit,
                )
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Couldn't prefetch recommended row %s", row.title)
                null
            }

        private fun preloadFirstRowPosters(rows: List<HomeRowLoadingState>) {
            runCatching {
                val density = context.resources?.displayMetrics?.density ?: return
                if (density <= 0f) return
                val first =
                    rows.firstOrNull { it is HomeRowLoadingState.Success && it.items.isNotEmpty() } as? HomeRowLoadingState.Success
                        ?: return
                val options = ApprovedHomeLayout.applyPresentation(first.viewOptions)
                val heightPx = (options.heightDp * density).roundToInt()
                if (heightPx <= 0) return
                val loader = context.imageLoader
                first.items
                    .asSequence()
                    .filterNotNull()
                    .take(PRELOAD_POSTER_COUNT)
                    .forEach { item ->
                        val episode = item.type == BaseItemKind.EPISODE
                        val ratio = if (episode) options.episodeAspectRatio.ratio else options.aspectRatio.ratio
                        val widthPx = (options.heightDp * ratio * density).roundToInt()
                        if (widthPx <= 0) return@forEach
                        val imageType = if (episode) options.episodeImageType.imageType else options.imageType.imageType
                        val url =
                            item.imageUrlOverride
                                ?: imageUrlService.getItemImageUrl(item, imageType, null, heightPx, options.useSeries)
                                ?: return@forEach
                        loader.enqueue(
                            ImageRequest
                                .Builder(context)
                                .data(url)
                                .size(widthPx, heightPx)
                                .build(),
                        )
                    }
            }
        }

        private fun rowsToSave(rows: List<HomeRowLoadingState>): List<SavedRow>? {
            if (rows.isEmpty()) return null
            val bounded = rows.take(MAX_ROWS)
            val saved =
                bounded.map { row ->
                    if (row is HomeRowLoadingState.Success && row.items !is RequestPager<*>) {
                        SavedRow(
                            title = row.title,
                            items = row.items.filterNotNull().take(MAX_ITEMS_PER_ROW),
                            viewOptions = row.viewOptions,
                            showViewMore = row.showViewMore,
                            pending = false,
                        )
                    } else {
                        SavedRow(
                            title = row.title,
                            items = emptyList(),
                            viewOptions = HomeRowViewOptions(),
                            showViewMore = false,
                            pending = true,
                        )
                    }
                }
            return saved.takeIf { list -> list.any { !it.pending && it.items.isNotEmpty() } }
        }

        private fun encodeBounded(saved: Saved): ByteArray? {
            var candidate = saved
            while (candidate.rows.isNotEmpty()) {
                val bytes = encode(candidate)
                if (bytes.size <= MAX_FILE_BYTES) return bytes
                if (candidate.rows.size <= 1) return null
                // Trim trailing lower-priority rows (e.g. distant streaming Top 10 rows) first.
                val trimmed = candidate.rows.dropLast(1)
                if (trimmed.none { !it.pending && it.items.isNotEmpty() }) return null
                candidate = candidate.copy(rows = trimmed)
            }
            return null
        }

        companion object {
            private val json = Json { ignoreUnknownKeys = true }
            private val fileLock = Any()

            private const val MAGIC = 0x57504C31 // WPL1
            private const val PREFIX_BYTES = 8 // magic + CRC32

            const val MAX_ITEMS_PER_ROW = 40
            const val MAX_ROWS = 20
            const val MAX_FILE_BYTES = 300 * 1024
            const val MAX_FILES = 32
            val MAX_AGE = 3.days
            private val PREFETCH_FRESH_DISK = 10.minutes
            private const val PREFETCH_STAGGER_MS = 350L
            private const val PRELOAD_POSTER_COUNT = 6

            private val CORE_PREFETCH_TITLES = setOf(R.string.recently_released, R.string.recently_added)

            internal fun memoryKeyFor(
                epoch: Long,
                serverId: UUID,
                userId: UUID,
                parentId: UUID,
                suggestionsType: BaseItemKind,
                maxItemsPerRow: Int?,
                enableRewatchingNextUp: Boolean?,
            ): String = "$epoch-${serverId}_${userId}_${parentId}_${suggestionsType}_${maxItemsPerRow}_$enableRewatchingNextUp"

            internal fun policyHash(policy: UserPolicy?): String {
                val digest = MessageDigest.getInstance("SHA-256")
                digest.update(json.encodeToString(policy).encodeToByteArray())
                return digest.digest().toHexString()
            }

            private fun checksum(bytes: ByteArray): Int =
                CRC32().apply { update(bytes, PREFIX_BYTES, bytes.size - PREFIX_BYTES) }.value.toInt()

            internal fun encode(saved: Saved): ByteArray {
                val payload = json.encodeToString(saved).encodeToByteArray()
                val buffer = ByteBuffer.allocate(PREFIX_BYTES + payload.size)
                buffer
                    .putInt(MAGIC)
                    .putInt(0)
                    .put(payload)
                buffer.putInt(4, checksum(buffer.array()))
                return buffer.array()
            }

            internal fun decode(bytes: ByteArray): Saved {
                require(bytes.size in (PREFIX_BYTES + 1)..MAX_FILE_BYTES)
                val buffer = ByteBuffer.wrap(bytes)
                require(buffer.int == MAGIC)
                val expected = buffer.int
                require(checksum(bytes) == expected)
                val saved = json.decodeFromString<Saved>(bytes.decodeToString(PREFIX_BYTES))
                require(saved.rows.size <= MAX_ROWS && saved.rows.all { it.items.size <= MAX_ITEMS_PER_ROW })
                return saved
            }

            private fun dir(context: Context) = File(context.cacheDir, "saved-library-rows")

            private fun file(
                context: Context,
                serverId: UUID,
                userId: UUID,
                parentId: UUID,
            ) = File(dir(context), "${serverId}_${userId}_$parentId.bin")

            fun purgeUser(
                context: Context,
                serverId: UUID,
                userId: UUID,
            ) {
                runCatching {
                    synchronized(fileLock) {
                        val prefix = "${serverId}_${userId}_"
                        dir(context).listFiles { file -> file.name.startsWith(prefix) }?.forEach { it.delete() }
                    }
                }.onFailure { Timber.w(it, "Couldn't purge saved library rows for user") }
            }

            fun purgeServer(
                context: Context,
                serverId: UUID,
            ) {
                runCatching {
                    synchronized(fileLock) {
                        val prefix = "${serverId}_"
                        dir(context).listFiles { file -> file.name.startsWith(prefix) }?.forEach { it.delete() }
                    }
                }.onFailure { Timber.w(it, "Couldn't purge saved library rows for server") }
            }

            private fun trim(
                context: Context,
                now: Long,
            ) {
                val files = dir(context).listFiles { file -> file.name.endsWith(".bin") }?.toList() ?: return
                val (expired, kept) = files.partition { now - it.lastModified() > MAX_AGE.inWholeMilliseconds }
                expired.forEach { it.delete() }
                kept.sortedByDescending { it.lastModified() }.drop(MAX_FILES).forEach { it.delete() }
            }
        }
    }
