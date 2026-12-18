package com.github.damontecres.wholphin.services

import android.content.Context
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.size.Scale
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.ApprovedHomeLayout
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.HomeRowConfig
import com.github.damontecres.wholphin.data.model.HomeRowViewOptions
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.leanback.widget.card.CardImages
import com.github.damontecres.wholphin.preferences.HomePagePreferences
import com.github.damontecres.wholphin.preferences.PrefContentScale
import com.github.damontecres.wholphin.ui.components.isKidOrUnknown
import com.github.damontecres.wholphin.ui.main.settings.Library
import com.github.damontecres.wholphin.ui.util.StringProvider
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import com.github.damontecres.wholphin.util.RequestPager
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.jellyfin.sdk.model.api.UserPolicy
import timber.log.Timber
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.days

/**
 * An adult's Home as it was last time, on this TV, per profile (speed plan step 17, 2026-11): Home is painted from it
 * at once and its rows are then refreshed in place, instead of the loading picture staying up until every row has
 * come back from the server. The kids Home has its own, stricter copy ([KidHomeCache]); this one is never a kid's.
 *
 * Rules:
 * - Adults only. It is read and written only while the session has no kid content rules
 *   ([KidContentGuard.currentPolicy] is null): never for a kid, and never for an unknown profile on a protected TV.
 *   A profile that turns out to be a kid's has its copy removed ([delete]).
 * - It is only read back for the same server, profile incarnation (its saved row, so a profile removed and added
 *   again starts empty), access policy and layout ([layoutKey]).
 * - It is removed with the profile or server ([purgeUser], [purgeServer]) and expires after [MAX_AGE].
 * - What is saved is what the rows showed: only rows that loaded, within [MAX_ITEMS_PER_ROW], [MAX_ROWS],
 *   [MAX_FILE_BYTES] and [MAX_FILES]. A card can be out of date for the moment it takes its row to refresh.
 */
@Singleton
class SavedHome
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val kidContentGuard: KidContentGuard,
    ) {
        @Serializable
        data class Saved(
            val serverId: String,
            val userId: String,
            /** The saved profile's row: a profile removed and added again has a new one */
            val profileRowId: Int,
            val layout: String,
            val savedAt: Long,
            val libraries: List<Library>,
            val rows: List<SavedRow>,
        ) {
            /** In-process only. A write or purge during decode or settings resolution invalidates this read. */
            @Transient
            internal var readRevision: Long? = null

            /** The opening keeps its own verified bytes only until this read is completed or rejected. */
            @Transient
            internal var deferredRows: DeferredRows? = null

            /** True once [preloadOpeningPosters] has already enqueued this snapshot's opening posters into Coil. */
            @Transient
            internal var postersPreloaded: Boolean = false
        }

        @Serializable
        data class SavedRow(
            val title: StringProvider,
            val items: List<SavedItem>,
            val viewOptions: HomeRowViewOptions,
            val rowType: HomeRowConfig?,
            val showViewMore: Boolean,
            val pending: Boolean = false,
        ) {
            fun toRow(): HomeRowLoadingState =
                if (pending) {
                    HomeRowLoadingState.Pending(title)
                } else {
                    HomeRowLoadingState.Success(
                        title = title,
                        items =
                            items.map { saved ->
                                // Copying a BaseItem rebuilds its badges and resets cached details. Most cards have no library.
                                saved.libraryId?.let { saved.item.copy(libraryId = UUID.fromString(it)) } ?: saved.item
                            },
                        viewOptions = viewOptions,
                        rowType = rowType,
                        showViewMore = showViewMore,
                    )
                }
        }

        /** A card; its library is kept beside it because [BaseItem.libraryId] isn't part of a saved [BaseItem] */
        @Serializable
        data class SavedItem(
            val item: BaseItem,
            val libraryId: String? = null,
        )

        @Serializable
        private class Header(
            val opening: Saved,
            val deferred: List<RowHint>,
        )

        @Serializable
        internal class RowHint(
            val title: StringProvider,
            val size: Int,
        )

        internal class DeferredRows(
            private val bytes: ByteArray,
            private val offset: Int,
            private val hints: List<RowHint>,
        ) {
            var shown: List<HomeRowLoadingState>? = null
            var discardCorrupt: (() -> Unit)? = null

            fun decode(): List<SavedRow> {
                val rows = json.decodeFromString<List<SavedRow>>(bytes.decodeToString(offset))
                require(rows.size == hints.size)
                rows.forEachIndexed { i, row ->
                    require(row.title == hints[i].title && row.items.size == hints[i].size)
                }
                return rows
            }
        }

        /** Exposed for tests */
        internal var clock: () -> Long = System::currentTimeMillis

        /** Whether the session is an adult's: the only kind a saved Home is read or written for */
        suspend fun adultSession(): Boolean = kidContentGuard.currentPolicy() == null

        private class Opening(
            val epoch: Long,
            val revision: Long,
            val read: Deferred<Saved?>,
        )

        private val opening = AtomicReference<Opening?>()

        /**
         * Initialize the generated serializers used by both the first page and the layout check.
         * Their caches are class-level. No files or candidates here. [prepare] still needs
         * the published session and its live policy.
         */
        internal fun prepareSerializers() {
            HomeRowConfig.serializer()
            HomeRowViewOptions.serializer()
            StringProvider.serializer()
            Header.serializer()
            Saved.serializer()
            SavedRow.serializer()
            SavedItem.serializer()
            BaseItem.serializer()
            BaseItemDto.serializer()
            UserItemDataDto.serializer()
        }

        /**
         * Strictly private speculative decode started only on an unprotected single-profile adult TV while
         * GET /Users/Me is in flight. Never touches [opening], emits no PerfTrace markers, and is cancelled
         * and discarded unless live verification confirms the same adult profile.
         */
        internal fun decodeSpeculative(user: JellyfinUser): Saved? {
            if (!PerfFeatures.home || isKidOrUnknown(user)) return null
            return readCandidate(user, trace = null, preview = true)
        }

        /** Only the cold, gated restore starts this read. The first Home consumes it, even on a miss. */
        internal fun prepare(
            scope: CoroutineScope,
            repository: ServerRepository,
            user: JellyfinUser,
        ) {
            if (!PerfFeatures.home || isKidOrUnknown(user)) return
            val epoch = repository.sessionEpoch.value
            val revision = currentRevision()
            val trace = PerfTrace.token()
            val read =
                scope.async(WholphinDispatchers.IO) {
                    try {
                        val dto = repository.currentUserDto
                        if (repository.currentUser != user || dto == null || dto.id != user.id || !permitsSnapshot(dto.policy) ||
                            !adultSession() || repository.sessionEpoch.value != epoch
                        ) {
                            return@async null
                        }
                        val ready =
                            readCandidate(user, trace, preview = true)?.takeIf { repository.sessionEpoch.value == epoch }
                        if (ready != null && repository.currentUser == user &&
                            repository.currentUserDto?.let { it.id == user.id && permitsSnapshot(it.policy) } == true &&
                            adultSession() && repository.sessionEpoch.value == epoch
                        ) {
                            preloadOpeningPosters(context, ready)
                            ready.postersPreloaded = true
                        }
                        ready
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.w(ex, "Home snapshot unavailable")
                        null
                    }
                }
            opening.getAndSet(Opening(epoch, revision, read))?.read?.cancel()
        }

        /**
         * Adopts a private [predecoded] speculative snapshot ONLY after live verification confirms the
         * published adult session, policy, profileRowId, epoch, and file revision.
         */
        internal fun prepare(
            scope: CoroutineScope,
            repository: ServerRepository,
            user: JellyfinUser,
            predecoded: Deferred<Saved?>,
        ) {
            if (!PerfFeatures.home || isKidOrUnknown(user)) {
                predecoded.cancel()
                return
            }
            val epoch = repository.sessionEpoch.value
            val revision = currentRevision()
            val trace = PerfTrace.token()
            val read =
                scope.async(WholphinDispatchers.IO) {
                    try {
                        val dto = repository.currentUserDto
                        if (repository.currentUser != user || dto == null || dto.id != user.id || !permitsSnapshot(dto.policy) ||
                            !adultSession() || repository.sessionEpoch.value != epoch
                        ) {
                            predecoded.cancel()
                            return@async null
                        }
                        val candidate = predecoded.await()
                        val verified =
                            if (candidate != null && isCurrentCopy(candidate) &&
                                candidate.serverId == user.serverId.toString() &&
                                candidate.userId == user.id.toString() &&
                                candidate.profileRowId == user.rowId &&
                                fresh(candidate)
                            ) {
                                PerfTrace.stage("home_cache_start", trace)
                                PerfTrace.stage("home_cache_read", trace)
                                PerfTrace.stage("home_cache_decoded", trace)
                                candidate.takeIf { repository.sessionEpoch.value == epoch }
                            } else {
                                readCandidate(user, trace, preview = true)?.takeIf { repository.sessionEpoch.value == epoch }
                            }
                        if (verified != null && repository.currentUser == user &&
                            repository.currentUserDto?.let { it.id == user.id && permitsSnapshot(it.policy) } == true &&
                            adultSession() && repository.sessionEpoch.value == epoch
                        ) {
                            preloadOpeningPosters(context, verified)
                            verified.postersPreloaded = true
                        }
                        verified
                    } catch (ex: CancellationException) {
                        predecoded.cancel()
                        throw ex
                    } catch (ex: Exception) {
                        Timber.w(ex, "Home snapshot unavailable")
                        null
                    }
                }
            opening.getAndSet(Opening(epoch, revision, read))?.read?.cancel()
        }

        internal suspend fun openingCandidate(
            user: JellyfinUser,
            epoch: Long,
            trace: Long?,
        ): Saved? {
            val prepared = opening.getAndSet(null)
            if (prepared == null || prepared.epoch != epoch || prepared.revision != currentRevision()) {
                return readCandidate(user, trace, preview = true)
            }
            return try {
                prepared.read.await()?.takeIf { prepared.revision == currentRevision() && isCurrentCopy(it) }
            } catch (ex: CancellationException) {
                // The preparation belongs to another scope. Its cancellation alone is a cache miss.
                currentCoroutineContext().ensureActive()
                null
            }
        }

        internal fun isCurrentCopy(saved: Saved): Boolean = saved.readRevision?.let { it == currentRevision() } ?: true

        /** The saved Home for exactly this profile ([user]'s server, id and saved row) and [layout], if any and not expired */
        fun read(
            user: JellyfinUser,
            layout: String,
        ): Saved? = readCandidate(user)?.takeIf { it.layout == layout }

        /** Decode while the layout is being resolved. Only [matchingRows] may turn this into visible cards. */
        internal fun readCandidate(
            user: JellyfinUser,
            trace: Long? = PerfTrace.token(),
            preview: Boolean = false,
        ): Saved? {
            val revision = currentRevision()
            val file = file(context, user.serverId, user.id)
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
                PerfTrace.stage("home_cache_start", trace)
                if (!file.exists()) {
                    PerfTrace.stage("home_cache_absent", trace)
                    return null
                }
                if (length > MAX_FILE_BYTES) {
                    discardInvalid()
                    return null
                }
                val bytes = file.readBytes()
                PerfTrace.stage("home_cache_read", trace)
                if (bytes.size >= 4 && ByteBuffer.wrap(bytes).int != MAGIC) {
                    PerfTrace.stage("home_cache_legacy", trace)
                }
                val saved = decode(bytes, preview)
                saved.readRevision = revision
                saved.deferredRows?.discardCorrupt = ::discardInvalid
                PerfTrace.stage("home_cache_decoded", trace)
                if (!fresh(saved)) {
                    PerfTrace.stage("home_cache_expired", trace)
                    discardInvalid()
                    return null
                }
                saved.takeIf {
                    isCurrentCopy(it) && it.serverId == user.serverId.toString() && it.userId == user.id.toString() &&
                        it.profileRowId == user.rowId
                }
            } catch (ex: Exception) {
                PerfTrace.stage("home_cache_corrupt", trace)
                Timber.w(ex, "Couldn't read the saved Home")
                discardInvalid()
                null
            }
        }

        private fun fresh(saved: Saved): Boolean {
            val now = clock()
            return saved.savedAt in (now - MAX_AGE.inWholeMilliseconds)..now
        }

        /** Finish the same bytes once. A replacement or purge invalidates both stages. */
        internal fun remainingRows(
            preview: Saved,
            user: JellyfinUser,
            layout: String,
            rowCount: Int,
        ): List<HomeRowLoadingState>? {
            val deferred = synchronized(preview) { preview.deferredRows.also { preview.deferredRows = null } } ?: return null
            if (!matches(preview, user, layout, rowCount)) return null
            return try {
                val tail = deferred.decode()
                val split = rowCount - tail.size
                // Reuse the visible rows, including library-specific cards that cost a BaseItem copy.
                val first = deferred.shown?.take(split) ?: preview.rows.take(split).map { it.toRow() }
                (first + tail.map { it.toRow() }).takeIf { matches(preview, user, layout, rowCount) }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                // A malformed id or enum in a deferred item can first be detected on this pass.
                // The original revision, length and modification time guard against deleting a newer save.
                deferred.discardCorrupt?.invoke()
                Timber.w(ex, "Unable to read the remaining saved Home rows")
                null
            }
        }

        /** Re-check ownership and age after waiting for settings. An all-empty snapshot cannot supply initial focus. */
        private fun matches(
            saved: Saved,
            user: JellyfinUser,
            layout: String,
            rowCount: Int,
        ): Boolean =
            saved.layout == layout && saved.rows.size == rowCount && fresh(saved) &&
                saved.serverId == user.serverId.toString() && saved.userId == user.id.toString() &&
                saved.profileRowId == user.rowId && saved.rows.any { !it.pending && it.items.isNotEmpty() } && isCurrentCopy(saved)

        internal fun matchingRows(
            saved: Saved,
            user: JellyfinUser,
            layout: String,
            rowCount: Int,
        ): List<HomeRowLoadingState>? {
            if (!matches(saved, user, layout, rowCount)) return null
            return saved.rows.map { it.toRow() }.also { saved.deferredRows?.shown = it }
        }

        /**
         * [rows] as they can be saved, or null if Home isn't fully loaded (a row still loading or failed), has too many
         * rows, or holds a row whose cards aren't all in memory.
         */
        fun rowsToSave(rows: List<HomeRowLoadingState>): List<SavedRow>? {
            if (rows.isEmpty() || rows.size > MAX_ROWS) return null
            return rows.map { row ->
                if (row !is HomeRowLoadingState.Success || row.items is RequestPager<*>) return null
                SavedRow(
                    title = row.title,
                    items =
                        row.items
                            .filterNotNull()
                            .take(MAX_ITEMS_PER_ROW)
                            .map { SavedItem(it, it.libraryId?.toString()) },
                    viewOptions = row.viewOptions,
                    rowType = row.rowType,
                    showViewMore = row.showViewMore,
                )
            }
        }

        /** Never renew stale cards from a failed row. Keep only this load’s successful, bounded rows. */
        fun readyRows(rows: List<HomeRowLoadingState>): List<SavedRow>? {
            if (rows.size > MAX_ROWS) return null
            val saved =
                rows.map { row ->
                    rowsToSave(listOf(row))?.singleOrNull()
                        ?: SavedRow(row.title, emptyList(), HomeRowViewOptions(), null, false, pending = true)
                }
            return saved.takeIf { list -> list.any { it.items.isNotEmpty() } }
        }

        /**
         * Saves [saved], then trims old and surplus files. Serialised with [purgeUser] and [purgeServer]: [stillValid] is
         * asked inside that lock right before the file is written, so a Home is never written back for a profile removed
         * meanwhile or a session that has moved on.
         */
        fun write(
            saved: Saved,
            stillValid: () -> Boolean,
        ) = synchronized(fileLock) {
            if (!stillValid()) return@synchronized
            fileRevision++
            val file = file(context, UUID.fromString(saved.serverId), UUID.fromString(saved.userId))
            try {
                val bytes = encode(saved)
                val size = bytes.size
                if (size > MAX_FILE_BYTES) {
                    Timber.w("Home is too big to save (%d bytes)", size)
                    file.delete()
                    return@synchronized
                }
                val temp = File(file.apply { parentFile?.mkdirs() }.parentFile, file.name + ".tmp")
                temp.writeBytes(bytes)
                if (!temp.renameTo(file)) temp.delete()
                trim(context, clock())
            } catch (ex: Exception) {
                Timber.w(ex, "Couldn't save Home")
                file.delete()
            }
        }

        /** Removes the saved Home for [userId] on [serverId] (eg the profile is a kid's now) */
        fun delete(
            serverId: UUID,
            userId: UUID,
        ) = purgeUser(context, serverId, userId)

        companion object {
            private val json = Json { ignoreUnknownKeys = true }

            // HomeFragment initially binds only through the first populated row. Include a title
            // even when Continue Watching is empty and the first populated row is a service strip.
            internal const val OPENING_ROWS = 1

            // One atomic file. The CRC covers the split offset and both UTF-8 JSON payloads.
            // The tail has no separate owner or lifetime and is never reopened from disk.
            private const val MAGIC = 0x57504831 // WPH1
            private const val PREFIX_BYTES = 12 // magic, CRC32, split offset

            private fun checksum(bytes: ByteArray): Int = CRC32().apply { update(bytes, 8, bytes.size - 8) }.value.toInt()

            private fun checkLimits(rows: List<SavedRow>) {
                require(rows.size <= MAX_ROWS && rows.all { it.items.size <= MAX_ITEMS_PER_ROW })
            }

            internal fun encode(saved: Saved): ByteArray {
                checkLimits(saved.rows)
                var split = 0
                var populated = 0
                while (split < saved.rows.size && populated < OPENING_ROWS) {
                    val row = saved.rows[split++]
                    if (!row.pending && row.items.isNotEmpty() && row.rowType?.let(StreamingCollections::isStreamingRow) != true) {
                        populated++
                    }
                }
                // DOWN from Continue Watching should reach the adjacent service tiles immediately.
                // They are short collection records, so keep them with the first title row even
                // when the rest of the saved file is still being decoded.
                if (saved.rows
                        .getOrNull(split)
                        ?.rowType
                        ?.let(StreamingCollections::isStreamingRow) == true
                ) {
                    split++
                }
                val later = saved.rows.drop(split)
                val header = Header(saved.copy(rows = saved.rows.take(split)), later.map { RowHint(it.title, it.items.size) })
                val first = json.encodeToString(header).encodeToByteArray()
                val tail = if (later.isEmpty()) byteArrayOf() else json.encodeToString(later).encodeToByteArray()
                val offset = PREFIX_BYTES + first.size
                val buffer = ByteBuffer.allocate(offset + tail.size)
                buffer
                    .putInt(MAGIC)
                    .putInt(0)
                    .putInt(offset)
                    .put(first)
                    .put(tail)
                buffer.putInt(4, checksum(buffer.array()))
                return buffer.array()
            }

            internal fun decode(
                bytes: ByteArray,
                preview: Boolean,
            ): Saved {
                require(bytes.size <= MAX_FILE_BYTES)
                val buffer = ByteBuffer.wrap(bytes)
                if (buffer.int != MAGIC) {
                    // Older installs wrote a single Saved object. Read it once, upgrade on the next live save.
                    return json.decodeFromString<Saved>(bytes.decodeToString()).also { checkLimits(it.rows) }
                }
                val expected = buffer.int
                val offset = buffer.int
                require(offset in (PREFIX_BYTES + 1)..bytes.size && checksum(bytes) == expected)
                val header = json.decodeFromString<Header>(bytes.decodeToString(PREFIX_BYTES, offset))
                val first = header.opening
                val hints = header.deferred
                checkLimits(first.rows)
                require(first.rows.size + hints.size <= MAX_ROWS && hints.all { it.size in 0..MAX_ITEMS_PER_ROW })
                require(hints.isEmpty() == (offset == bytes.size))
                if (hints.isEmpty()) return first
                // The split is a write-time choice. Previous builds can have a different screen size.
                require(first.rows.any { !it.pending && it.items.isNotEmpty() })
                val deferred = DeferredRows(bytes, offset, hints)
                if (!preview) return first.copy(rows = first.rows + deferred.decode())
                val placeholders = hints.map { SavedRow(it.title, emptyList(), HomeRowViewOptions(), null, false, pending = true) }
                return first.copy(rows = first.rows + placeholders).also { it.deferredRows = deferred }
            }

            /** Writes, deletes and purges of saved Homes, one at a time: a purge waits for a write in progress */
            private val fileLock = Any()

            // One speculative opening per process. Invalidate conservatively on any write, including those
            // that trim other files, and on the static account/server purges outside the injected instance.
            private var fileRevision = 0L

            private fun currentRevision(): Long = synchronized(fileLock) { fileRevision }

            const val MAX_ITEMS_PER_ROW = 40
            const val MAX_ROWS = 40
            const val MAX_FILE_BYTES = 4 * 1024 * 1024
            const val MAX_FILES = 16
            val MAX_AGE = 3.days

            private fun dir(context: Context) = File(context.cacheDir, "saved-home")

            private fun file(
                context: Context,
                serverId: UUID,
                userId: UUID,
            ) = File(dir(context), "${serverId}_$userId.json")

            internal fun permitsSnapshot(policy: UserPolicy?): Boolean =
                !BuildConfig.KID_PROFILES_ENABLED ||
                    (policy != null && !policy.isDisabled && policy.maxParentalRating == null)

            /**
             * Fixed WeaselPlex rows can survive Alpha rebuilds with the same version code, row definitions,
             * title resources, settings and freshly verified policy. Each stable release has a new version code.
             * Custom layouts can store other resources and destinations, so keep their version boundary.
             */
            fun layoutKey(
                settings: HomePageResolvedSettings,
                prefs: HomePagePreferences,
                policy: UserPolicy? = null,
            ): String = layoutKey(settings, prefs, policy, BuildConfig.VERSION_CODE)

            private data class LayoutKeyInput(
                val settings: HomePageResolvedSettings,
                val prefs: HomePagePreferences,
                val policy: UserPolicy?,
                val versionCode: Int,
            )

            private val layoutKeyCache =
                object : LinkedHashMap<LayoutKeyInput, String>(8, 0.75f, true) {
                    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<LayoutKeyInput, String>?): Boolean = size > 8
                }

            internal fun layoutKey(
                settings: HomePageResolvedSettings,
                prefs: HomePagePreferences,
                policy: UserPolicy?,
                versionCode: Int,
            ): String {
                val cacheKey = LayoutKeyInput(settings, prefs, policy, versionCode)
                synchronized(layoutKeyCache) { layoutKeyCache[cacheKey] }?.let { return it }
                val digest = MessageDigest.getInstance("SHA-256")
                if (BuildConfig.FLAVOR == "weaselfin") {
                    // The combined row's displayed title differs from its settings title.
                    digest.update("fixed-home-2|$versionCode|${R.string.continue_watching}|".encodeToByteArray())
                    digest.update(json.encodeToString(settings.rows.map { it.title }).encodeToByteArray())
                    digest.update(json.encodeToString(policy).encodeToByteArray())
                } else {
                    digest.update("${BuildConfig.VERSION_NAME}|$versionCode|".encodeToByteArray())
                }
                digest.update(json.encodeToString(settings.rows.map { it.config }).encodeToByteArray())
                digest.update(prefs.toByteArray())
                return digest.digest().toHexString().also { computed ->
                    synchronized(layoutKeyCache) { layoutKeyCache[cacheKey] = computed }
                }
            }

            /** Removes the saved Home of profile [userId] on [serverId]: the profile was removed from this TV */
            fun purgeUser(
                context: Context,
                serverId: UUID,
                userId: UUID,
            ) {
                // Never in the way of the removal itself
                runCatching {
                    synchronized(fileLock) {
                        fileRevision++
                        file(context, serverId, userId).delete()
                    }
                }.onFailure { Timber.w(it, "Couldn't remove the saved Home") }
            }

            /** Removes every saved Home for [serverId]: the server was removed from this TV */
            fun purgeServer(
                context: Context,
                serverId: UUID,
            ) {
                runCatching {
                    synchronized(fileLock) {
                        fileRevision++
                        dir(context)
                            .listFiles { file ->
                                file.name.startsWith("${serverId}_")
                            }?.forEach { it.delete() }
                    }
                }.onFailure { Timber.w(it, "Couldn't remove the saved Homes") }
            }

            /**
             * Pre-decodes the first visible Home posters into Coil's MemoryCache immediately after
             * adult session verification, matching [com.github.damontecres.wholphin.leanback.widget.card.BannerCardView]
             * exact dimensions and Coil [Scale] so the first bound frame hits MemoryCache in 0 ms.
             */
            internal fun preloadOpeningPosters(
                context: Context,
                saved: Saved,
                limit: Int = 10,
            ) {
                runCatching {
                    val density = context.resources?.displayMetrics?.density ?: return
                    if (density <= 0f) return
                    val imageUrlService = CardImages.imageUrlService(context)
                    val loader = SingletonImageLoader.get(context)
                    var enqueued = 0
                    for (savedRow in saved.rows) {
                        if (enqueued >= limit) break
                        if (savedRow.pending || savedRow.items.isEmpty()) continue
                        val options = ApprovedHomeLayout.applyPresentation(savedRow.viewOptions)
                        val heightPx = (options.heightDp * density).roundToInt()
                        if (heightPx <= 0) continue
                        for (savedItem in savedRow.items) {
                            if (enqueued >= limit) break
                            val item = savedItem.item
                            val episode = item.type == BaseItemKind.EPISODE
                            val ratio = if (episode) options.episodeAspectRatio.ratio else options.aspectRatio.ratio
                            val widthPx = (options.heightDp * ratio * density).roundToInt()
                            if (widthPx <= 0) continue
                            val imageType = if (episode) options.episodeImageType.imageType else options.imageType.imageType
                            val prefScale = if (episode) options.episodeContentScale else options.contentScale
                            val coilScale =
                                when (prefScale) {
                                    PrefContentScale.CROP, PrefContentScale.FILL -> Scale.FILL
                                    else -> Scale.FIT
                                }
                            val url =
                                item.imageUrlOverride
                                    ?: imageUrlService.getItemImageUrl(item, imageType, null, heightPx, options.useSeries)
                                    ?: continue
                            loader.enqueue(
                                ImageRequest
                                    .Builder(context)
                                    .data(url)
                                    .size(widthPx, heightPx)
                                    .scale(coilScale)
                                    .build(),
                            )
                            enqueued++
                        }
                    }
                }
            }

            /** Removes saved Homes past [MAX_AGE] (eg of profiles no longer here), then the oldest beyond [MAX_FILES] */
            internal fun trim(
                context: Context,
                now: Long,
            ) {
                val files = dir(context).listFiles { file -> file.name.endsWith(".json") }?.toList() ?: return
                val (expired, kept) = files.partition { now - it.lastModified() > MAX_AGE.inWholeMilliseconds }
                expired.forEach { it.delete() }
                kept.sortedByDescending { it.lastModified() }.drop(MAX_FILES).forEach { it.delete() }
            }
        }
    }
