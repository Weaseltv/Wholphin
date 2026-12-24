package com.github.damontecres.wholphin.services

import android.content.Context
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.api.seerr.RequestApi
import com.github.damontecres.wholphin.api.seerr.SeerrApiClient
import com.github.damontecres.wholphin.api.seerr.infrastructure.ClientException
import com.github.damontecres.wholphin.api.seerr.model.MediaInfo
import com.github.damontecres.wholphin.api.seerr.model.MediaRequest
import com.github.damontecres.wholphin.api.seerr.model.Season
import com.github.damontecres.wholphin.api.seerr.model.SeasonRequest
import com.github.damontecres.wholphin.api.seerr.model.User
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.DiscoverItem
import com.github.damontecres.wholphin.data.model.SeerrAvailability
import com.github.damontecres.wholphin.data.model.SeerrItemType
import com.github.damontecres.wholphin.data.model.SeerrPermission
import com.github.damontecres.wholphin.data.model.TitleKey
import com.github.damontecres.wholphin.data.model.hasPermission
import com.github.damontecres.wholphin.isPlayback
import com.github.damontecres.wholphin.services.hilt.DefaultCoroutineScope
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jellyfin.sdk.model.api.ImageType
import timber.log.Timber
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class RequestEvent(
    val key: String,
    val requestId: Int,
    val scopeKey: String? = null,
)

/** Season signatures can change without a new user-facing milestone. Keep the wire key intact. */
internal fun String.requestPresentationKey(): String {
    val parts = split('|', limit = 5)
    return if (parts.size == 5 && parts[0] == "v1" && parts[3] == "partial") {
        parts.take(4).joinToString("|")
    } else {
        this
    }
}

internal fun RequestEvent.presentationKey(): String = key.requestPresentationKey()

/** Transient submission feedback; never saved or counted as a ready notification. */
data class RequestSubmission(
    val item: RequestStatusItem,
    val updated: Boolean,
    val createdAt: Long = android.os.SystemClock.uptimeMillis(),
)

@Serializable
data class RequestNotificationStore(
    val enabled: Boolean = true,
    val initialized: Boolean = false,
    val awaitingBaseline: Set<Int> = emptySet(),
    val baselined: Set<Int> = emptySet(),
    val seeded: Set<Int> = emptySet(),
    val delivered: Set<String> = emptySet(),
    val pending: List<RequestEvent> = emptyList(),
    val unread: Set<Int> = emptySet(),
    val downloadObserved: Set<Int> = emptySet(),
)

data class RequestsState(
    val scope: String? = null,
    val ownerRowId: Int? = null,
    val items: List<RequestStatusItem> = emptyList(),
    val connected: Boolean = false,
    val loading: Boolean = false,
    val lastUpdated: Instant? = null,
    val error: String? = null,
    val syncComplete: Boolean = false,
    val notifications: RequestNotificationStore = RequestNotificationStore(),
    val submission: RequestSubmission? = null,
    /** Presentation only. Never used by notification, action or removal logic. */
    val preview: List<RequestStatusItem> = emptyList(),
) {
    val badgeCount: Int get() = items.count { it.stage.ready && it.request.id in notifications.unread }
}

@Serializable
private data class SlimSeasonSnapshot(
    val seasonNumber: Int? = null,
    val status: Int? = null,
    val status4k: Int? = null,
)

@Serializable
private data class SlimMediaSnapshot(
    val tmdbId: Int? = null,
    val status: Int? = null,
    val status4k: Int? = null,
    val updatedAt: String? = null,
    val jellyfinMediaId: String? = null,
    val jellyfinMediaId4k: String? = null,
    val seasons: List<SlimSeasonSnapshot>? = null,
)

@Serializable
private data class SlimRequestSnapshot(
    val id: Int,
    val status: Int,
    val type: String? = null,
    val is4k: Boolean? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val requestedById: Int? = null,
    val requestedSeasons: List<Int>? = null,
    val media: SlimMediaSnapshot? = null,
    val ready: Boolean = false,
    val downloadObserved: Boolean = false,
    val availabilityDate: String? = null,
)

@Serializable
private data class SavedRequestsSnapshot(
    val version: Int = SNAPSHOT_VERSION,
    val scopeKey: String,
    val ownerRowId: Int,
    val savedAtMillis: Long,
    val items: List<SlimRequestSnapshot> = emptyList(),
)

@Serializable
private data class SavedMetadataEntry(
    val type: String,
    val tmdbId: Int,
    val title: String? = null,
    val posterPath: String? = null,
    val releaseDate: String? = null,
    val availabilityDate: String? = null,
    val cachedAt: Long,
)

@Serializable
private data class SavedMetadataCache(
    val version: Int = METADATA_CACHE_VERSION,
    val entries: List<SavedMetadataEntry> = emptyList(),
)

private const val SNAPSHOT_VERSION = 1
private const val METADATA_CACHE_VERSION = 1
private const val DELTA_WARM_SYNC_MAX_AGE_MS = 15 * 60_000L
private const val DELTA_TAKE = 10
private const val LIST_PAGE = 50

/** Opening the Requests page reads everything again unless that was done this recently */
private const val FULL_SYNC_ON_OPEN_MS = 60_000L

/** Before reading the list again because a request was added or cancelled while it was read */
private const val SUPERSEDED_SYNC_PAUSE_MS = 1_000L

/** The minute check over a full-screen player, where neither the list nor a ready card can show */
private const val PLAYBACK_CHECK_INTERVAL_MS = 5 * 60_000L

/** Partly available shows whose seasons one quick check reads, in turn */
private const val TV_DETAILS_PER_CHECK = 4
private const val METADATA_TTL_MS = 7L * 24 * 60 * 60 * 1000L
private const val METADATA_BATCH_MS = 50L
private const val METADATA_DISK_SAVE_DELAY_MS = 250L

/** One foreground coordinator, one captured client/user per generation, one durable notification store. */
@Singleton
class RequestStatusRepository
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        val progress: RequestProgressRepository,
        private val service: SeerrService,
        private val connections: SeerrServerRepository,
        private val servers: ServerRepository,
        private val keyValue: KeyValueService,
        private val navigation: NavigationManager,
        @param:DefaultCoroutineScope private val scope: CoroutineScope,
    ) {
        private data class Session(
            val current: CurrentSeerr,
            val client: SeerrApiClient,
            val key: String,
            val generation: Long,
        )

        private data class PendingMetadata(
            val id: Int,
            val item: DiscoverItem,
            val availabilityDate: LocalDate?,
        )

        private val cacheJson = Json { ignoreUnknownKeys = true }
        private val cacheDir: File?
            get() = runCatching { context.cacheDir }.getOrNull()?.takeIf { !it.path.isNullOrEmpty() }
        private val mutex = Mutex()

        // Incremented under mutex when the list itself changes: a finished sync, or a request added or cancelled here.
        // Metadata, read receipts and rows read again meanwhile ([rowsReadDuringSync]) are merged at commit.
        private var revision = 0L

        /** Rows [refreshRequest] read since the running [sync] started. Guarded by [mutex]. */
        private val rowsReadDuringSync = mutableMapOf<Int, RequestStatusItem>()
        private val probeMutex = Mutex()
        private val liveHints = Channel<Unit>(Channel.CONFLATED)
        private val liveRows = java.util.concurrent.ConcurrentHashMap<Int, Session>()

        @Volatile private var session: Session? = null

        @Volatile private var generation = 0L

        @Volatile private var listedCurrent: CurrentSeerr? = null

        @Volatile private var lastFullSyncAtMs = 0L
        internal var nowMillis: () -> Long = { System.nanoTime() / 1_000_000L }

        /** The later page of the unfinished list the last quick check read ([readUnfinished]) */
        @Volatile private var unfinishedPage = 0

        /** Seerr's unfinished total minus the rows held here, after the last check. A change means a request left or joined. */
        @Volatile private var unfinishedGap = 0

        // When each show's seasons were last read by a quick check, as a running number
        @Volatile private var tvDetailTurn = 0L
        private val tvDetailTurns = java.util.concurrent.ConcurrentHashMap<Int, Long>()
        private val probeTimes = mutableMapOf<String, Long>()
        private val missing = mutableMapOf<Int, Int>()
        private val metadataCache =
            java.util.concurrent.ConcurrentHashMap<Pair<String?, Int>, Pair<DiscoverItem, LocalDate?>>()
        private val diskMetadata = java.util.concurrent.ConcurrentHashMap<Pair<String, Int>, SavedMetadataEntry>()

        @Volatile private var diskMetadataLoaded = false
        private val availabilityCheckedThisSession =
            java.util.concurrent.ConcurrentHashMap
                .newKeySet<Pair<String?, Int>>()
        private val metadataInFlight = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
        private val metadataSemaphore = Semaphore(3)
        private val pendingMetadataLock = Any()
        private val pendingMetadata = linkedMapOf<Int, PendingMetadata>()
        private var metadataFlushJob: Job? = null
        private var metadataDiskSaveJob: Job? = null
        private val wake = Channel<Unit>(Channel.CONFLATED)
        private val _state = MutableStateFlow(RequestsState())
        val state: StateFlow<RequestsState> = _state.asStateFlow()
        private val visiblePages =
            java.util.concurrent.atomic
                .AtomicInteger(0)
        val myRequestsVisible: Boolean get() = visiblePages.get() > 0

        init {
            scope.launch {
                connections.connection.collect { connection ->
                    if (connections.connection.value !== connection) return@collect
                    if (connection !is SeerrConnectionStatus.Success) {
                        var clearDiskSnapshots = false
                        mutex.withLock {
                            if (connections.connection.value !== connection) return@withLock
                            val hadScope = _state.value.scope != null
                            generation++
                            session = null
                            if (connection is SeerrConnectionStatus.NotConfigured) {
                                lastFullSyncAtMs = 0L
                                clearPendingMetadata()
                                metadataCache.clear()
                                availabilityCheckedThisSession.clear()
                                _state.value = RequestsState()
                                val user = servers.currentUser
                                val isKidOrUnknown = user != null && !SeerrKidGuard.isConfirmedAdult(user.id, servers.currentUserDto)
                                clearDiskSnapshots = hadScope || isKidOrUnknown
                                if (clearDiskSnapshots) {
                                    diskMetadata.clear()
                                    diskMetadataLoaded = false
                                }
                            } else {
                                _state.update {
                                    it.copy(
                                        connected = false,
                                        loading = false,
                                    )
                                }
                            }
                            syncProgressPollingFlag()
                        }
                        if (clearDiskSnapshots) {
                            scope.launch(WholphinDispatchers.IO) { clearAllSnapshots() }
                        }
                    }
                    refresh()
                }
            }
        }

        private fun syncProgressPollingFlag() {
            val st = _state.value
            progress.setHasInProgressRequests(st.connected && st.items.any { !it.stage.terminal })
        }

        private fun clearPendingMetadata() {
            synchronized(pendingMetadataLock) {
                pendingMetadata.clear()
                metadataFlushJob?.cancel()
                metadataFlushJob = null
            }
        }

        private fun snapshotDir(): File? = cacheDir?.let { File(it, "requests-sync") }

        private fun snapshotFile(scopeKey: String): File? {
            val dir = snapshotDir() ?: return null
            val digest = MessageDigest.getInstance("SHA-256").digest(scopeKey.toByteArray(Charsets.UTF_8))
            val hex = digest.joinToString("") { "%02x".format(it) }
            return File(dir, "$hex.json")
        }

        private fun metadataFile(): File? = cacheDir?.let { File(it, "requests-metadata.json") }

        private fun clearAllSnapshots() {
            runCatching {
                snapshotDir()?.listFiles()?.forEach { it.delete() }
            }
        }

        private fun loadDiskMetadataIfNeeded() {
            if (diskMetadataLoaded) return
            val file =
                metadataFile() ?: run {
                    diskMetadataLoaded = true
                    return
                }
            val now = System.currentTimeMillis()
            val parsed =
                runCatching {
                    if (!file.exists()) return@runCatching null
                    cacheJson.decodeFromString<SavedMetadataCache>(file.readText())
                }.getOrNull()
            if (parsed != null && parsed.version == METADATA_CACHE_VERSION) {
                for (entry in parsed.entries) {
                    if (entry.cachedAt + METADATA_TTL_MS > now && entry.tmdbId > 0) {
                        diskMetadata[entry.type to entry.tmdbId] = entry
                    }
                }
            }
            diskMetadataLoaded = true
        }

        private fun scheduleMetadataDiskSave() {
            synchronized(pendingMetadataLock) {
                if (metadataDiskSaveJob?.isActive == true) return
                metadataDiskSaveJob =
                    scope.launch(WholphinDispatchers.IO) {
                        delay(METADATA_DISK_SAVE_DELAY_MS)
                        saveDiskMetadataNow()
                    }
            }
        }

        private fun saveDiskMetadataNow() {
            val file = metadataFile() ?: return
            val now = System.currentTimeMillis()
            val valid =
                diskMetadata.values.filter { it.cachedAt + METADATA_TTL_MS > now }
            writeAtomically(file, cacheJson.encodeToString(SavedMetadataCache(entries = valid)))
        }

        private fun readRawSnapshot(
            scopeKey: String,
            ownerRowId: Int,
        ): SavedRequestsSnapshot? {
            val file = snapshotFile(scopeKey) ?: return null
            if (!file.exists()) return null
            val saved =
                runCatching {
                    cacheJson.decodeFromString<SavedRequestsSnapshot>(file.readText())
                }.getOrNull() ?: return null
            if (saved.version != SNAPSHOT_VERSION || saved.scopeKey != scopeKey || saved.ownerRowId != ownerRowId) {
                return null
            }
            return saved
        }

        private fun hydrateSnapshot(
            saved: SavedRequestsSnapshot,
            current: CurrentSeerr,
            notifications: RequestNotificationStore,
        ): Pair<List<RequestStatusItem>, Long> {
            val items =
                saved.items.map { slim ->
                    val media =
                        slim.media?.let { m ->
                            MediaInfo(
                                tmdbId = m.tmdbId,
                                status = m.status,
                                status4k = m.status4k,
                                updatedAt = m.updatedAt,
                                jellyfinMediaId = m.jellyfinMediaId,
                                jellyfinMediaId4k = m.jellyfinMediaId4k,
                                seasons =
                                    m.seasons?.map { s ->
                                        Season(
                                            seasonNumber = s.seasonNumber,
                                            status = s.status,
                                            status4k = s.status4k,
                                        )
                                    },
                            )
                        }
                    val req =
                        MediaRequest(
                            id = slim.id,
                            status = slim.status,
                            media = media,
                            createdAt = slim.createdAt,
                            updatedAt = slim.updatedAt,
                            requestedBy = slim.requestedById?.let { User(id = it) },
                            is4k = slim.is4k,
                            type = slim.type,
                            seasons = slim.requestedSeasons?.map { SeasonRequest(seasonNumber = it) },
                        )
                    val cachedMeta = cachedMetadataFor(req, current)
                    val availDate =
                        slim.availabilityDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                            ?: cachedMeta?.second
                    val downloadSeen = slim.downloadObserved || slim.id in notifications.downloadObserved
                    val stage = deriveRequestStage(req, availDate, downloadSeen)
                    // Confirmed terminal rows with complete season evidence stay fresh so unchanged TV shows skip request/{id} on cold start.
                    val fresh = slim.ready && stage.terminal && (req.type != "tv" || req.media?.seasons != null)
                    RequestStatusItem(
                        request = req,
                        stage = stage,
                        item = cachedMeta?.first,
                        fresh = fresh,
                        availabilityDate = availDate,
                        requestedAt = parseRequestedAt(req.createdAt),
                    )
                }
            return items to saved.savedAtMillis
        }

        private fun saveSnapshotAsync(
            scopeKey: String,
            ownerRowId: Int,
            items: List<RequestStatusItem>,
        ) {
            val file = snapshotFile(scopeKey) ?: return
            val slimItems =
                items.map { row ->
                    val req = row.request
                    val media = req.media
                    SlimRequestSnapshot(
                        id = req.id,
                        status = req.status,
                        type = req.type,
                        is4k = req.is4k,
                        createdAt = req.createdAt,
                        updatedAt = req.updatedAt,
                        requestedById = req.requestedBy?.id,
                        requestedSeasons = req.seasons?.mapNotNull { it.seasonNumber },
                        media =
                            media?.let { m ->
                                SlimMediaSnapshot(
                                    tmdbId = m.tmdbId,
                                    status = m.status,
                                    status4k = m.status4k,
                                    updatedAt = m.updatedAt,
                                    jellyfinMediaId = m.jellyfinMediaId,
                                    jellyfinMediaId4k = m.jellyfinMediaId4k,
                                    seasons =
                                        m.seasons?.map { s ->
                                            SlimSeasonSnapshot(
                                                seasonNumber = s.seasonNumber,
                                                status = s.status,
                                                status4k = s.status4k,
                                            )
                                        },
                                )
                            },
                        ready = row.fresh && row.stage.terminal && (req.type != "tv" || media?.seasons != null),
                        downloadObserved = row.stage.downloadObserved,
                        availabilityDate = row.availabilityDate?.toString(),
                    )
                }
            val payload =
                SavedRequestsSnapshot(
                    scopeKey = scopeKey,
                    ownerRowId = ownerRowId,
                    savedAtMillis = System.currentTimeMillis(),
                    items = slimItems,
                )
            scope.launch(WholphinDispatchers.IO) {
                writeAtomically(file, cacheJson.encodeToString(payload))
            }
        }

        private fun writeAtomically(
            target: File,
            text: String,
        ) {
            runCatching {
                val dir = target.parentFile ?: return
                dir.mkdirs()
                val tmp = File.createTempFile("req-", ".tmp", dir)
                try {
                    tmp.writeText(text)
                    if (!tmp.renameTo(target)) {
                        target.writeText(text)
                    }
                } finally {
                    if (tmp.exists()) tmp.delete()
                }
            }.onFailure { Timber.w(it, "Could not persist requests cache") }
        }

        private fun cachedMetadataFor(
            request: MediaRequest,
            current: CurrentSeerr,
        ): Pair<DiscoverItem, LocalDate?>? {
            val type = request.type ?: return null
            val tmdb = request.media?.tmdbId ?: return null
            val key = type to tmdb
            metadataCache[key]?.let { return it }
            val saved = diskMetadata[type to tmdb] ?: return null
            if (saved.cachedAt + METADATA_TTL_MS <= System.currentTimeMillis()) {
                diskMetadata.remove(type to tmdb)
                return null
            }
            val releaseDate = saved.releaseDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val availabilityDate = saved.availabilityDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: releaseDate
            val availability =
                SeerrAvailability.from(if (request.is4k == true) request.media?.status4k else request.media?.status)
                    ?: SeerrAvailability.UNKNOWN
            val posterUrl =
                runCatching {
                    service.createImageUrlSync(ImageType.PRIMARY, saved.posterPath, request.media)
                }.getOrNull() ?: saved.posterPath?.takeIf { it.isNotBlank() }?.let {
                    current.imageUrlBuilder(ImageType.PRIMARY, it)
                }
            val item =
                DiscoverItem(
                    id = tmdb,
                    type = SeerrItemType.fromString(type),
                    title = saved.title,
                    subtitle = null,
                    overview = null,
                    availability = availability,
                    releaseDate = releaseDate,
                    posterUrl = posterUrl,
                    backDropUrl = null,
                    logoUrl = null,
                    jellyfinItemId = request.media?.jellyfinId(request.is4k == true),
                )
            return (item to availabilityDate).also { metadataCache[key] = it }
        }

        private fun current(s: Session): Boolean =
            session === s && generation == s.generation &&
                servers.currentUser?.rowId == s.current.user.jellyfinUserRowId &&
                service.api === s.client &&
                (connections.connection.value as? SeerrConnectionStatus.Success)?.current === s.current

        private fun key(c: CurrentSeerr): String {
            val url =
                c.server.url
                    .trimEnd('/')
                    .removeSuffix("/api/v1")
            val pinned = BuildConfig.DEFAULT_SEERR_URL.trimEnd('/').removeSuffix("/api/v1")
            return "request_notifications_${if (url == pinned) "weaselplex" else url}|${c.config.id}"
        }

        suspend fun runForeground(): Unit =
            coroutineScope {
                launch {
                    for (hint in liveHints) {
                        delay(100) // Coalesce a snapshot's changed requests without refreshing history.
                        val changed =
                            liveRows.entries.mapNotNull { (id, owner) ->
                                if (liveRows.remove(id, owner)) id to owner else null
                            }
                        for ((id, owner) in changed) refreshRequest(owner, id)
                        delay(2_000)
                    }
                }
                launch {
                    progress.runForeground(
                        onRecord = ::onLiveRecord,
                        onDeleted = { requestCanonicalRefresh(it) },
                        onAuthIssue = { client ->
                            scope.launch {
                                session?.takeIf { it.client === client && current(it) }?.let { probeSession(it) }
                            }
                        },
                    )
                }
                var previous: Session? = null
                var failures = 0
                var resumed = true
                // The first foreground pass always reads the latest session and history.
                // Satisfy any earlier conflated wake with it, preserving signals during this read.
                wake.tryReceive()
                while (currentCoroutineContext().isActive) {
                    val s =
                        mutex.withLock {
                            val c = (connections.connection.value as? SeerrConnectionStatus.Success)?.current
                            if (c == null || servers.currentUser?.rowId != c.user.jellyfinUserRowId) {
                                if (session != null) {
                                    generation++
                                    session = null
                                }
                                if (c != null) _state.value = RequestsState()
                                return@withLock null
                            }
                            val client = service.api
                            val existing = session
                            if (!resumed && existing != null && current(existing)) return@withLock existing
                            val k = key(c)
                            val oldState = _state.value
                            val (store, snapshot) =
                                if (oldState.scope != k && cacheDir != null) {
                                    coroutineScope {
                                        val storeDeferred = async { readStore(k) }
                                        val rawDeferred =
                                            async(WholphinDispatchers.IO) {
                                                loadDiskMetadataIfNeeded()
                                                readRawSnapshot(k, c.user.jellyfinUserRowId)
                                            }
                                        val loadedStore = storeDeferred.await()
                                        val raw = rawDeferred.await()
                                        loadedStore to raw?.let { hydrateSnapshot(it, c, loadedStore) }
                                    }
                                } else {
                                    readStore(k) to null
                                }
                            // A reconnect/profile change can finish while the journal or snapshot is being read.
                            if ((connections.connection.value as? SeerrConnectionStatus.Success)?.current !== c ||
                                service.api !== client || servers.currentUser?.rowId != c.user.jellyfinUserRowId
                            ) {
                                return@withLock null
                            }
                            generation++
                            Session(c, client, k, generation).also {
                                session = it
                                if (oldState.scope != k) {
                                    missing.clear()
                                    metadataInFlight.clear()
                                    clearPendingMetadata()
                                    availabilityCheckedThisSession.clear()
                                    lastFullSyncAtMs = 0L
                                    unfinishedPage = 0
                                    unfinishedGap = 0
                                    tvDetailTurns.clear()
                                }
                                _state.value =
                                    if (oldState.scope == k) {
                                        oldState.copy(connected = true, notifications = store, ownerRowId = c.user.jellyfinUserRowId)
                                    } else {
                                        RequestsState(
                                            scope = k,
                                            items = snapshot?.first.orEmpty(),
                                            connected = true,
                                            lastUpdated = snapshot?.second?.let(Instant::ofEpochMilli),
                                            notifications = store,
                                            ownerRowId = c.user.jellyfinUserRowId,
                                        )
                                    }
                                syncProgressPollingFlag()
                            }
                        }
                    resumed = false
                    val waitMillis =
                        if (s == null) {
                            failures = 0
                            60_000L
                        } else {
                            if (s !== previous) failures = 0
                            previous = s
                            val ok = sync(s)
                            // Never leave the foreground worker parked on a superseded client/session.
                            // StateFlow may conflate a reconnect back to an equal account value.
                            if (!current(s)) continue
                            failures = if (ok) 0 else (failures + 1).coerceAtMost(4)
                            when {
                                failures > 0 -> listOf(60_000L, 120_000L, 300_000L, 600_000L)[failures - 1]

                                // Also discover requests created elsewhere while the known list is idle.
                                else -> 60_000L
                            }
                        }
                    val woken = withTimeoutOrNull(waitMillis) { wake.receive() } != null
                    if (!woken) awaitPlaybackEnd(PLAYBACK_CHECK_INTERVAL_MS - waitMillis)
                }
            }

        /** Holds the next check back while a player fills the screen, for [limitMillis] at most. Any wake still ends the wait. */
        private suspend fun awaitPlaybackEnd(limitMillis: Long) {
            if (limitMillis <= 0 ||
                !navigation.backStackFlow.value
                    .lastOrNull()
                    .isPlayback
            ) {
                return
            }
            withTimeoutOrNull(limitMillis) {
                merge(
                    wake.receiveAsFlow(),
                    navigation.backStackFlow.filter { !it.lastOrNull().isPlayback }.map { },
                ).first()
            }
        }

        fun refresh() {
            wake.trySend(Unit)
        }

        fun acceptsProgress(value: RequestProgressState): Boolean {
            val s = session ?: return false
            return current(s) && value.client === s.client && value.seerrUserId == s.current.config.id &&
                value.ownerRowId == s.current.user.jellyfinUserRowId
        }

        internal suspend fun readTitles(
            client: SeerrApiClient,
            keys: Set<TitleKey>,
            detail: Boolean,
        ): Map<TitleKey, TitleProgress> {
            val s = session?.takeIf { it.client === client && current(it) } ?: return emptyMap()
            val reader = progress.titleReader(client) ?: return emptyMap()
            val result = reader.read(keys, detail) { probeSession(s) }
            return if (current(s)) result else emptyMap()
        }

        fun refreshVisible() {
            progress.refresh(allowRetry = true)
            refresh()
        }

        fun setVisible(visible: Boolean) {
            visiblePages.updateAndGet { (it + if (visible) 1 else -1).coerceAtLeast(0) }
            if (visible) {
                // A quick check can't see every change to a finished title, so opening the page reads them all
                if (nowMillis() - lastFullSyncAtMs >= FULL_SYNC_ON_OPEN_MS) lastFullSyncAtMs = 0L
                refresh()
                progress.setVisible(myRequestsVisible)
                markOpened(dispatched = true)
            } else {
                progress.setVisible(myRequestsVisible)
            }
        }

        private fun requestCanonicalRefresh(id: Int) {
            val owner = session?.takeIf { current(it) } ?: return
            liveRows[id] = owner
            liveHints.trySend(Unit)
        }

        private fun onLiveRecord(record: RequestProgressRecord) {
            val row = _state.value.items.firstOrNull { it.request.id == record.requestId }
            if (row == null) {
                requestCanonicalRefresh(record.requestId)
                return
            }
            if (!record.matches(row) || record.stale) return
            val availability =
                when (row.stage.kind) {
                    RequestStageKind.READY -> "full"
                    RequestStageKind.PARTIAL -> "partial"
                    else -> "none"
                }
            val seasonsChanged =
                record.seasons.any { season ->
                    val old =
                        row.request.media
                            ?.seasons
                            ?.firstOrNull { it.seasonNumber == season.n }
                    val oldStatus = if (record.is4k) old?.status4k else old?.status
                    val oldAvailability =
                        when (oldStatus) {
                            5 -> "full"
                            4 -> "partial"
                            else -> "none"
                        }
                    season.availability != oldAvailability
                }
            if (!row.fresh || record.availability != availability || seasonsChanged ||
                record.seerrStatus?.let { it != row.request.status } == true
            ) {
                requestCanonicalRefresh(record.requestId)
            }
        }

        /** Progress records omit library IDs and ownership: verify only the affected request. */
        private suspend fun refreshRequest(
            s: Session,
            id: Int,
        ) {
            val ticket =
                mutex.withLock {
                    if (!current(s)) return
                    if (_state.value.items.none { it.request.id == id } || !_state.value.notifications.initialized) {
                        refresh()
                        return
                    }
                    revision
                }
            try {
                val detail = s.client.requestApi.requestRequestIdGet(id.toString())
                mutex.withLock {
                    if (!current(s)) return
                    if (ticket != revision) {
                        // The list was replaced meanwhile and may already be newer: read this row again, not the list
                        requestCanonicalRefresh(id)
                        return
                    }
                    val prior = _state.value.items.firstOrNull { it.request.id == id } ?: return
                    if (detail.id != id || detail.requestedBy?.id != s.current.config.id ||
                        detail.type != prior.request.type || detail.media?.tmdbId != prior.request.media?.tmdbId ||
                        (detail.is4k == true) != (prior.request.is4k == true)
                    ) {
                        refresh()
                        return@withLock
                    }
                    // Incomplete season evidence cannot replace a good row or produce a ready event.
                    if (detail.type == "tv" && detail.media?.seasons == null) return@withLock
                    val cached = cachedMetadataFor(detail, s.current)
                    val metadata = prior.item ?: cached?.first
                    val availabilityDate = prior.availabilityDate ?: cached?.second
                    val next =
                        RequestStatusItem(
                            detail,
                            deriveRequestStage(
                                detail,
                                availabilityDate,
                                prior.stage.downloadObserved || id in _state.value.notifications.downloadObserved,
                            ),
                            metadata,
                            true,
                            availabilityDate,
                            requestedAt =
                                if (prior.request.createdAt ==
                                    detail.createdAt
                                ) {
                                    prior.requestedAt
                                } else {
                                    parseRequestedAt(detail.createdAt)
                                },
                        )
                    val items =
                        _state.value.items
                            .map { if (it.request.id == id) next else it }
                            .sortedByDescending { it.request.updatedAt ?: "" }
                    val store = trackEvents(_state.value.notifications, items, s.key, emptySet())
                    if (store != _state.value.notifications) keyValue.save(s.key, store)
                    if (!current(s)) return@withLock
                    missing.remove(id)
                    // Keep every other row, its metadata and images on screen throughout this read.
                    _state.update { it.copy(items = items, notifications = store, lastUpdated = Instant.now()) }
                    rowsReadDuringSync[id] = next
                    syncProgressPollingFlag()
                    saveSnapshotAsync(s.key, s.current.user.jellyfinUserRowId, items)
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                if (!current(s)) return
                Timber.w("Request detail refresh paused: %s", ex.javaClass.simpleName)
                val code = (ex as? ClientException)?.statusCode
                if (code == 404) {
                    refresh() // Existing full-sync confirmation owns deletion/history.
                } else if (code == 401 || (code == 403 && listedCurrent === s.current)) {
                    probeSession(s)
                }
            }
        }

        private fun MediaRequest.modifiedAt(): String = maxOf(updatedAt ?: "", media?.updatedAt ?: "")

        private fun rowChangedFrom(
            prior: RequestStatusItem?,
            row: MediaRequest,
        ): Boolean {
            if (prior == null) return true
            return prior.request.updatedAt != row.updatedAt ||
                prior.request.status != row.status ||
                prior.request.media?.updatedAt != row.media?.updatedAt ||
                prior.request.media?.status != row.media?.status ||
                prior.request.media?.status4k != row.media?.status4k
        }

        /**
         * Shared Wave 1 / Wave 2 TV season-reuse predicate so delta and full sync never disagree and trigger a serial Wave 2 RTT.
         * Terminal TV rows with complete seasons reuse prior seasons while unchanged.
         * Freshly listed non-terminal TV rows with no partial/available seasons (`media.status` not 4/5) also reuse prior
         * seasons while unchanged, because Seerr promotes `media.status` to 4 or 5 whenever any season becomes available.
         */
        private fun canReusePriorTvSeasons(
            prior: RequestStatusItem?,
            row: MediaRequest,
            freshlyListed: Boolean,
        ): Boolean {
            if (prior == null || !prior.fresh) return false
            val priorSeasons = prior.request.media?.seasons ?: return false
            if (rowChangedFrom(prior, row)) return false
            if (prior.stage.terminal) return true
            if (!freshlyListed) return false
            val is4k = row.is4k == true
            val mediaStatus = if (is4k) row.media?.status4k else row.media?.status
            if (mediaStatus in setOf(4, 5)) return false
            return priorSeasons.all { (if (is4k) it.status4k else it.status) !in setOf(4, 5) }
        }

        /**
         * Whether Seerr's "unavailable" filter lists this request: waiting for approval or approved, and its title not
         * fully available, failed or deleted. Must match that filter, since [sync] compares its total with these rows.
         */
        private fun MediaRequest.listedUnfinished(): Boolean =
            status in 1..2 && ((if (is4k == true) media?.status4k else media?.status) ?: 0) in 1..4

        private fun Map<Int, MediaRequest>.unfinishedCount(): Int = values.count { it.listedUnfinished() }

        private data class UnfinishedRows(
            val rows: List<MediaRequest>,
            val total: Int?,
        )

        /**
         * The unfinished requests in at most two list calls however many there are: the newest page every time and the
         * later pages in turn. The total covers them all, so [sync] still notices a request leaving a page not read.
         */
        private suspend fun readUnfinished(s: Session): UnfinishedRows {
            suspend fun page(index: Int) =
                s.client.requestApi.requestGet(
                    take = LIST_PAGE,
                    skip = index * LIST_PAGE,
                    filter = RequestApi.FilterRequestGet.UNAVAILABLE,
                    sort = RequestApi.SortRequestGet.ADDED,
                    requestedBy = s.current.config.id,
                )
            val first = page(0)
            val pages = first.pageInfo?.pages ?: 1
            val later =
                if (pages > 1) {
                    unfinishedPage = unfinishedPage % (pages - 1) + 1
                    page(unfinishedPage).results.orEmpty()
                } else {
                    emptyList()
                }
            return UnfinishedRows(
                (first.results.orEmpty() + later).filter { it.requestedBy?.id == s.current.config.id },
                first.pageInfo?.results,
            )
        }

        private sealed interface TrackedOutcome {
            data class Found(
                val item: RequestStatusItem,
                val detailFailed: Boolean,
            ) : TrackedOutcome

            data class Missing(
                val id: Int,
                val notFound: Boolean,
                val prior: RequestStatusItem?,
            ) : TrackedOutcome

            data object Ignore : TrackedOutcome
        }

        private suspend fun sync(s: Session): Boolean {
            val trace = PerfTrace.token()
            PerfTrace.stage("requests_sync_start", trace)
            val (ticket, base, absent) =
                mutex.withLock {
                    if (!current(s)) return false
                    _state.update { it.copy(loading = true) }
                    rowsReadDuringSync.clear()
                    Triple(revision, _state.value, missing.toMutableMap())
                }
            return try {
                val old = base.items.associateBy { it.request.id }
                val detailSemaphore = Semaphore(6)
                val rows = linkedMapOf<Int, MediaRequest>()
                val prefetchedTv = mutableMapOf<Int, List<Season>?>()
                val prefetchedTvRequests = mutableMapOf<Int, MediaRequest>()
                val attemptedTvPrefetch = mutableSetOf<Int>()
                var unfinishedTotal: Int? = null
                var complete = false
                var usedDelta = false

                // Delta warm sync: when full sync succeeded <15 min ago and we already hold items,
                // read only the 10 most recently modified rows, the list of unfinished requests when those
                // rows don't cover them, and the seasons of a few partly available shows.
                val canDelta =
                    base.syncComplete &&
                        old.isNotEmpty() &&
                        absent.isEmpty() &&
                        old.size < 1000 &&
                        lastFullSyncAtMs > 0L &&
                        (nowMillis() - lastFullSyncAtMs) in 0L until DELTA_WARM_SYNC_MAX_AGE_MS

                if (canDelta) {
                    val topDeltaIds =
                        base.items
                            .sortedByDescending { it.request.modifiedAt() }
                            .take(DELTA_TAKE)
                            .mapTo(hashSetOf()) { it.request.id }
                    val unfinishedIds =
                        old.values
                            .filter { !(it.fresh && it.stage.terminal) }
                            .map { it.request.id }
                    // The lists show a changed show at once and its seasons are then read below. These reads only
                    // look for a season that changed without its show changing, so a few in turn are enough.
                    val tvGroupsToPrefetch =
                        old.values
                            .filter { it.request.type == "tv" }
                            .groupBy { it.request.media?.tmdbId ?: -it.request.id }
                            .filterValues { group ->
                                group.any { !canReusePriorTvSeasons(it, it.request, freshlyListed = true) }
                            }.entries
                            .sortedBy { tvDetailTurns[it.key] ?: 0L }
                            .take(TV_DETAILS_PER_CHECK)
                            .associate { it.toPair() }
                    tvGroupsToPrefetch.keys.forEach { tvDetailTurns[it] = ++tvDetailTurn }
                    attemptedTvPrefetch.addAll(tvGroupsToPrefetch.keys)

                    val (deltaPage, prefetchedUnfinished, tvFetched) =
                        coroutineScope {
                            val pageDeferred =
                                async {
                                    s.client.requestApi.requestGet(
                                        take = DELTA_TAKE,
                                        skip = 0,
                                        filter = RequestApi.FilterRequestGet.ALL,
                                        sort = RequestApi.SortRequestGet.MODIFIED,
                                        requestedBy = s.current.config.id,
                                    )
                                }
                            val unfinishedDeferred =
                                if (unfinishedIds.any { it !in topDeltaIds }) async { readUnfinished(s) } else null
                            val tvDeferred =
                                tvGroupsToPrefetch.map { (groupKey, group) ->
                                    async {
                                        detailSemaphore.withPermit {
                                            val firstId = group.first().request.id
                                            try {
                                                val detail = s.client.requestApi.requestRequestIdGet(firstId.toString())
                                                if (detail.requestedBy?.id == s.current.config.id) {
                                                    groupKey to detail
                                                } else {
                                                    null
                                                }
                                            } catch (ex: CancellationException) {
                                                throw ex
                                            } catch (_: Exception) {
                                                null
                                            }
                                        }
                                    }
                                }
                            Triple(
                                pageDeferred.await(),
                                unfinishedDeferred?.await(),
                                tvDeferred.awaitAll().filterNotNull().toMap(),
                            )
                        }
                    if (!current(s)) return false
                    tvFetched.forEach { (groupKey, detail) ->
                        prefetchedTv[groupKey] = detail.media?.seasons
                        prefetchedTvRequests[detail.id] = detail
                    }

                    val totalResults = deltaPage.pageInfo?.results
                    val deltaRows = deltaPage.results.orEmpty().filter { it.requestedBy?.id == s.current.config.id }
                    val countMatches = totalResults == old.size
                    val allKnown = deltaRows.all { it.id in old }
                    val overflowed =
                        deltaRows.size >= DELTA_TAKE && deltaRows.all { row -> rowChangedFrom(old[row.id], row) }

                    if (countMatches && allKnown && !overflowed) {
                        val deltaRowIds = deltaRows.mapTo(hashSetOf()) { it.id }
                        val unfinished =
                            prefetchedUnfinished
                                ?: if (unfinishedIds.any { it !in deltaRowIds }) readUnfinished(s) else null
                        if (!current(s)) return false
                        unfinishedTotal = unfinished?.total
                        val listed = (unfinished?.rows.orEmpty() + deltaRows).associateBy { it.id }
                        val merged = linkedMapOf<Int, MediaRequest>()
                        old.values.forEach { merged[it.request.id] = it.request }
                        prefetchedTvRequests.forEach { (id, detail) -> if (id in merged) merged[id] = detail }
                        merged.putAll(listed)
                        // An unfinished request that finished without being modified leaves the filtered list, and
                        // the total no longer fits the rows held here. Only the full history says which one it was.
                        val noneLeft = unfinishedTotal == null || unfinishedTotal == merged.unfinishedCount() + unfinishedGap
                        if (merged.size == old.size && noneLeft) {
                            usedDelta = true
                            complete = true
                            listedCurrent = s.current
                            rows.putAll(merged)
                        }
                    }
                }

                val tvDetails = mutableMapOf<Int, List<Season>?>()
                if (!usedDelta) {
                    // Full sync: launch non-reusable TV detail fetches in parallel with requestGet pagination
                    // so two serial RTT waves collapse into one, and parallelize pages 1..N-1 once page 0 returns.
                    val tvGroupsToPrefetch =
                        if (old.isNotEmpty()) {
                            old.values
                                .filter { it.request.type == "tv" }
                                .groupBy { it.request.media?.tmdbId ?: -it.request.id }
                                .filterKeys { it !in prefetchedTv && it !in attemptedTvPrefetch }
                                .filterValues { group ->
                                    group.any { !canReusePriorTvSeasons(it, it.request, freshlyListed = true) }
                                }
                        } else {
                            emptyMap()
                        }

                    coroutineScope {
                        val parallelTv: Map<Int, Deferred<Pair<Int, List<Season>?>?>> =
                            tvGroupsToPrefetch.mapValues { (groupKey, group) ->
                                async {
                                    detailSemaphore.withPermit {
                                        val firstId = group.first().request.id
                                        try {
                                            val detail = s.client.requestApi.requestRequestIdGet(firstId.toString())
                                            if (detail.requestedBy?.id != s.current.config.id) {
                                                null
                                            } else {
                                                groupKey to detail.media?.seasons
                                            }
                                        } catch (ex: CancellationException) {
                                            throw ex
                                        } catch (_: Exception) {
                                            null
                                        }
                                    }
                                }
                            }

                        val firstPage =
                            s.client.requestApi.requestGet(
                                take = 50,
                                skip = 0,
                                filter = RequestApi.FilterRequestGet.ALL,
                                sort = RequestApi.SortRequestGet.ADDED,
                                requestedBy = s.current.config.id,
                            )
                        if (!current(s)) {
                            parallelTv.values.forEach { it.cancel() }
                            return@coroutineScope
                        }
                        val firstResults = firstPage.results.orEmpty()
                        firstResults.filter { it.requestedBy?.id == s.current.config.id }.forEach { rows[it.id] = it }
                        if (base.items.isEmpty() && rows.isNotEmpty()) {
                            val preview =
                                rows.values.take(50).map { request ->
                                    val cachedMeta = cachedMetadataFor(request, s.current)
                                    RequestStatusItem(
                                        request,
                                        RequestStage(RequestStageKind.CHECKING, "Checking"),
                                        item = cachedMeta?.first,
                                        fresh = false,
                                        availabilityDate = cachedMeta?.second,
                                        requestedAt = parseRequestedAt(request.createdAt),
                                    )
                                }
                            mutex.withLock {
                                if (current(s) && revision == ticket && _state.value.items.isEmpty()) {
                                    _state.update { it.copy(preview = preview) }
                                }
                            }
                        }
                        val firstPageInfo = firstPage.pageInfo
                        when {
                            (firstPageInfo?.page != null && firstPageInfo.pages != null && firstPageInfo.page >= firstPageInfo.pages) ||
                                firstResults.isEmpty() ||
                                firstResults.size < 50 -> {
                                complete = true
                            }

                            firstPageInfo?.pages != null && firstPageInfo.pages > 1 -> {
                                val targetPages = minOf(firstPageInfo.pages, 20)
                                val pageSemaphore = Semaphore(4)
                                val remainingPages =
                                    (1 until targetPages)
                                        .map { pageIndex ->
                                            async {
                                                pageSemaphore.withPermit {
                                                    s.client.requestApi.requestGet(
                                                        take = 50,
                                                        skip = pageIndex * 50,
                                                        filter = RequestApi.FilterRequestGet.ALL,
                                                        sort = RequestApi.SortRequestGet.ADDED,
                                                        requestedBy = s.current.config.id,
                                                    )
                                                }
                                            }
                                        }.awaitAll()
                                if (!current(s)) {
                                    parallelTv.values.forEach { it.cancel() }
                                    return@coroutineScope
                                }
                                var sawShortPage = false
                                for (page in remainingPages) {
                                    val results = page.results.orEmpty()
                                    results.filter { it.requestedBy?.id == s.current.config.id }.forEach { rows[it.id] = it }
                                    if (results.size < 50) sawShortPage = true
                                }
                                complete = firstPageInfo.pages <= 20 || sawShortPage
                            }

                            else -> {
                                var skip = firstResults.size
                                while (skip < 1000) {
                                    val page =
                                        s.client.requestApi.requestGet(
                                            take = 50,
                                            skip = skip,
                                            filter = RequestApi.FilterRequestGet.ALL,
                                            sort = RequestApi.SortRequestGet.ADDED,
                                            requestedBy = s.current.config.id,
                                        )
                                    if (!current(s)) {
                                        parallelTv.values.forEach { it.cancel() }
                                        return@coroutineScope
                                    }
                                    val results = page.results.orEmpty()
                                    results.filter { it.requestedBy?.id == s.current.config.id }.forEach { rows[it.id] = it }
                                    val pageInfo = page.pageInfo
                                    skip += results.size
                                    if ((pageInfo?.page != null && pageInfo.pages != null && pageInfo.page >= pageInfo.pages) ||
                                        results.isEmpty() ||
                                        results.size < 50
                                    ) {
                                        complete = true
                                        break
                                    }
                                }
                            }
                        }
                        if (!current(s)) {
                            parallelTv.values.forEach { it.cancel() }
                            return@coroutineScope
                        }
                        listedCurrent = s.current
                        if (!complete) Timber.w("Request sync reached 1,000-row cap")

                        val tvGroups =
                            rows.values
                                .filter { it.type == "tv" }
                                .groupBy { it.media?.tmdbId ?: -it.id }
                        // Cancel any speculative prefetches for TV shows no longer in the list.
                        parallelTv.forEach { (groupKey, deferred) ->
                            if (groupKey !in tvGroups) deferred.cancel()
                        }

                        val tvToFetch = mutableListOf<Pair<Int, MediaRequest>>()
                        val parallelToAwait = mutableListOf<Deferred<Pair<Int, List<Season>?>?>>()
                        for ((groupKey, group) in tvGroups) {
                            val first = group.first()
                            val unchanged =
                                group.all { row ->
                                    canReusePriorTvSeasons(old[row.id], row, freshlyListed = true)
                                }
                            when {
                                unchanged -> {
                                    parallelTv[groupKey]?.cancel()
                                    tvDetails[groupKey] = old[first.id]?.request?.media?.seasons
                                }

                                groupKey in prefetchedTv -> {
                                    parallelTv[groupKey]?.cancel()
                                    tvDetails[groupKey] = prefetchedTv[groupKey]
                                }

                                groupKey in attemptedTvPrefetch && group.none { row -> rowChangedFrom(old[row.id], row) } -> {
                                    parallelTv[groupKey]?.cancel()
                                }

                                parallelTv[groupKey] != null -> {
                                    parallelToAwait.add(parallelTv.getValue(groupKey))
                                }

                                else -> {
                                    tvToFetch.add(groupKey to first)
                                }
                            }
                        }
                        if (parallelToAwait.isNotEmpty() || tvToFetch.isNotEmpty()) {
                            val extraDeferred =
                                tvToFetch.map { (groupKey, first) ->
                                    async {
                                        detailSemaphore.withPermit {
                                            try {
                                                val detail = s.client.requestApi.requestRequestIdGet(first.id.toString())
                                                if (detail.requestedBy?.id != s.current.config.id) {
                                                    null
                                                } else {
                                                    groupKey to detail.media?.seasons
                                                }
                                            } catch (ex: CancellationException) {
                                                throw ex
                                            } catch (_: Exception) {
                                                null
                                            }
                                        }
                                    }
                                }
                            parallelToAwait.awaitAll().filterNotNull().forEach { (k, v) -> tvDetails[k] = v }
                            extraDeferred.awaitAll().filterNotNull().forEach { (k, v) -> tvDetails[k] = v }
                        }
                    }
                    if (!current(s)) return false
                    if (complete) unfinishedTotal?.let { unfinishedGap = it - rows.unfinishedCount() }
                } else {
                    // Hydrate TV details for delta sync: use Wave 1 prefetches and reuse unchanged seasons,
                    // fetching only a modified TV group.
                    val tvGroups =
                        rows.values
                            .filter { it.type == "tv" }
                            .groupBy { it.media?.tmdbId ?: -it.id }
                    val tvToFetch = mutableListOf<Pair<Int, MediaRequest>>()
                    for ((groupKey, group) in tvGroups) {
                        val first = group.first()
                        val changed = group.any { row -> rowChangedFrom(old[row.id], row) }
                        when {
                            groupKey in prefetchedTv -> {
                                tvDetails[groupKey] = prefetchedTv[groupKey]
                                // Read alongside the lists, so perhaps just before the change they show
                                if (changed) tvToFetch.add(groupKey to first)
                            }

                            groupKey in attemptedTvPrefetch && !changed -> {
                                // Already attempted in Wave 1 for the same unchanged row; avoid a serial retry RTT.
                            }

                            !changed && group.all { old[it.id]?.fresh == true } && old[first.id]?.request?.media?.seasons != null -> {
                                tvDetails[groupKey] = old[first.id]?.request?.media?.seasons
                            }

                            else -> {
                                tvDetailTurns[groupKey] = ++tvDetailTurn
                                tvToFetch.add(groupKey to first)
                            }
                        }
                    }
                    if (tvToFetch.isNotEmpty()) {
                        PerfTrace.stage("requests_delta_wave2_start", trace)
                        coroutineScope {
                            val tvDeferred =
                                tvToFetch.map { (groupKey, first) ->
                                    async {
                                        detailSemaphore.withPermit {
                                            try {
                                                val detail = s.client.requestApi.requestRequestIdGet(first.id.toString())
                                                if (detail.requestedBy?.id != s.current.config.id) {
                                                    null
                                                } else {
                                                    groupKey to detail.media?.seasons
                                                }
                                            } catch (ex: CancellationException) {
                                                throw ex
                                            } catch (_: Exception) {
                                                null
                                            }
                                        }
                                    }
                                }
                            tvDeferred.awaitAll().filterNotNull().forEach { (k, seasons) -> tvDetails[k] = seasons }
                        }
                    }
                }

                if (!current(s)) return false
                val detailFailures = mutableSetOf<Int>()
                val items =
                    rows.values
                        .map { row ->
                            val prior = old[row.id]
                            val hydrated =
                                if (row.type == "tv") {
                                    val seasons = tvDetails[row.media?.tmdbId ?: -row.id]
                                    if (seasons == null) {
                                        detailFailures.add(row.id)
                                        row.copy(media = row.media?.copy(seasons = prior?.request?.media?.seasons))
                                    } else {
                                        row.copy(media = row.media?.copy(seasons = seasons))
                                    }
                                } else {
                                    row
                                }
                            val fresh = row.id !in detailFailures
                            val downloadSeen =
                                row.id in base.notifications.downloadObserved || prior?.stage?.downloadObserved == true
                            val cachedMeta = if (prior?.item == null) cachedMetadataFor(hydrated, s.current) else null
                            val resolvedItem = prior?.item ?: cachedMeta?.first
                            val resolvedAvail = prior?.availabilityDate ?: cachedMeta?.second
                            val requestedAt =
                                if (prior != null && prior.request.createdAt == hydrated.createdAt) {
                                    prior.requestedAt
                                } else {
                                    parseRequestedAt(hydrated.createdAt)
                                }
                            RequestStatusItem(
                                hydrated,
                                if (fresh) {
                                    deriveRequestStage(hydrated, resolvedAvail, downloadSeen)
                                } else {
                                    prior?.stage
                                        ?: RequestStage(
                                            RequestStageKind.CHECKING,
                                            "Checking",
                                            detail = "Season status couldn't be refreshed",
                                        )
                                },
                                resolvedItem,
                                fresh,
                                resolvedAvail,
                                requestedAt,
                            )
                        }.toMutableList()
                val confirmedGone = mutableSetOf<Int>()
                var reconciled = true
                if (!usedDelta) {
                    val trackedIds =
                        old.keys + base.notifications.baselined +
                            base.notifications.pending
                                .map { it.requestId }
                    val toFetch = mutableListOf<Int>()
                    for (id in trackedIds) {
                        if (id in rows) {
                            absent.remove(id)
                            continue
                        }
                        val prior = old[id]
                        if (!complete) {
                            if (prior != null) items.add(prior.copy(fresh = false))
                            continue
                        }
                        toFetch.add(id)
                    }
                    if (toFetch.isNotEmpty()) {
                        val outcomes =
                            coroutineScope {
                                toFetch
                                    .map { id ->
                                        async {
                                            detailSemaphore.withPermit {
                                                if (!current(s)) return@withPermit TrackedOutcome.Ignore
                                                val prior = old[id]
                                                try {
                                                    val detail = s.client.requestApi.requestRequestIdGet(id.toString())
                                                    if (detail.requestedBy?.id == s.current.config.id) {
                                                        val fresh = detail.type != "tv" || detail.media?.seasons != null
                                                        val cachedMeta =
                                                            if (prior?.item ==
                                                                null
                                                            ) {
                                                                cachedMetadataFor(detail, s.current)
                                                            } else {
                                                                null
                                                            }
                                                        val resolvedItem = prior?.item ?: cachedMeta?.first
                                                        val resolvedAvail = prior?.availabilityDate ?: cachedMeta?.second
                                                        val requestedAt =
                                                            if (prior != null && prior.request.createdAt == detail.createdAt) {
                                                                prior.requestedAt
                                                            } else {
                                                                parseRequestedAt(detail.createdAt)
                                                            }
                                                        val item =
                                                            RequestStatusItem(
                                                                detail,
                                                                if (fresh) {
                                                                    deriveRequestStage(
                                                                        detail,
                                                                        resolvedAvail,
                                                                        id in base.notifications.downloadObserved ||
                                                                            prior?.stage?.downloadObserved == true,
                                                                    )
                                                                } else {
                                                                    prior?.stage
                                                                        ?: RequestStage(RequestStageKind.CHECKING, "Checking")
                                                                },
                                                                resolvedItem,
                                                                fresh,
                                                                resolvedAvail,
                                                                requestedAt,
                                                            )
                                                        TrackedOutcome.Found(item, detailFailed = !fresh)
                                                    } else {
                                                        TrackedOutcome.Ignore
                                                    }
                                                } catch (ex: CancellationException) {
                                                    throw ex
                                                } catch (ex: Exception) {
                                                    TrackedOutcome.Missing(
                                                        id = id,
                                                        notFound = (ex as? ClientException)?.statusCode == 404,
                                                        prior = prior,
                                                    )
                                                }
                                            }
                                        }
                                    }.awaitAll()
                            }
                        if (!current(s)) return false
                        for (outcome in outcomes) {
                            when (outcome) {
                                is TrackedOutcome.Found -> {
                                    if (outcome.detailFailed) detailFailures.add(outcome.item.request.id)
                                    items.add(outcome.item)
                                    absent.remove(outcome.item.request.id)
                                }

                                is TrackedOutcome.Missing -> {
                                    val count = if (outcome.notFound) (absent[outcome.id] ?: 0) + 1 else 0
                                    absent[outcome.id] = count
                                    if (count < 2) reconciled = false
                                    if (count < 2 && outcome.prior != null) {
                                        items.add(outcome.prior.copy(fresh = false))
                                    } else if (count >= 2) {
                                        confirmedGone.add(outcome.id)
                                    }
                                }

                                TrackedOutcome.Ignore -> {
                                    Unit
                                }
                            }
                        }
                    }
                }
                if (!current(s)) return false
                var superseded = false
                mutex
                    .withLock {
                        if (!current(s)) return@withLock false
                        if (ticket != revision) {
                            // A submission or cancellation won. Never overwrite it with the old history.
                            _state.update { it.copy(loading = false, preview = emptyList()) }
                            superseded = true
                            return@withLock true
                        }
                        // A live update read these rows with their seasons while the lists were on their way
                        items.replaceAll { row ->
                            val id = row.request.id
                            val read = rowsReadDuringSync[id]
                            if (read == null || (complete && id !in rows) ||
                                (row.fresh && row.request.modifiedAt() > read.request.modifiedAt())
                            ) {
                                row
                            } else {
                                detailFailures.remove(id)
                                read
                            }
                        }
                        missing.clear()
                        missing.putAll(absent)
                        val latestState = _state.value
                        val metadata = (latestState.items + latestState.preview).associateBy { it.request.id }
                        items.replaceAll { row ->
                            val cached = metadata[row.request.id]
                            if (cached?.item == null || cached.request.type != row.request.type ||
                                cached.request.media?.tmdbId != row.request.media?.tmdbId
                            ) {
                                row
                            } else {
                                row.copy(
                                    item = cached.item,
                                    availabilityDate = cached.availabilityDate,
                                    stage =
                                        if (!row.fresh) {
                                            row.stage
                                        } else {
                                            deriveRequestStage(
                                                row.request,
                                                cached.availabilityDate,
                                                row.stage.downloadObserved || row.request.id in latestState.notifications.downloadObserved,
                                            )
                                        },
                                )
                            }
                        }
                        val store = trackEvents(_state.value.notifications, items, s.key, confirmedGone)
                        if (store != _state.value.notifications) keyValue.save(s.key, store)
                        if (!current(s)) return@withLock false
                        val sortedItems = items.sortedByDescending { it.request.updatedAt ?: "" }
                        val syncCompleteNow = complete && detailFailures.isEmpty()
                        if (!usedDelta && syncCompleteNow) {
                            lastFullSyncAtMs = nowMillis()
                        }
                        _state.update { latest ->
                            latest.copy(
                                preview = emptyList(),
                                items = sortedItems,
                                loading = false,
                                lastUpdated = Instant.now(),
                                syncComplete = syncCompleteNow,
                                error =
                                    when {
                                        !complete -> "Showing a limited request history. Refresh to try again."
                                        detailFailures.isNotEmpty() -> "Some season statuses couldn't be refreshed."
                                        else -> null
                                    },
                                notifications = store,
                            )
                        }
                        revision++
                        syncProgressPollingFlag()
                        if (syncCompleteNow) {
                            saveSnapshotAsync(s.key, s.current.user.jellyfinUserRowId, sortedItems)
                        }
                        val finished = complete && reconciled && detailFailures.isEmpty()
                        PerfTrace.stage(if (finished) "requests_sync_complete" else "requests_sync_partial", trace)
                        Timber.d(
                            "Request status sync (%s): %d rows, %d pending updates",
                            if (usedDelta) "delta" else "full",
                            items.size,
                            store.pending.size,
                        )
                        true
                    }.also {
                        if (superseded) {
                            delay(SUPERSEDED_SYNC_PAUSE_MS)
                            refresh()
                        }
                    }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                mutex.withLock {
                    if (!current(s)) return false
                    Timber.w("Request status sync paused: %s", ex.javaClass.simpleName)
                    _state.update {
                        it.copy(
                            loading = false,
                            preview = emptyList(),
                            error = "Requests unavailable. Showing the last update.",
                            syncComplete = false,
                        )
                    }
                    syncProgressPollingFlag()
                }
                val code = (ex as? ClientException)?.statusCode
                if (code == 401 || (code == 403 && listedCurrent === s.current)) probeSession(s)
                false
            }
        }

        private suspend fun probeSession(s: Session) {
            probeMutex.withLock {
                if (!current(s)) return@withLock
                val now = System.currentTimeMillis()
                if (now - (probeTimes[s.key] ?: 0L) < 900_000L) return@withLock
                probeTimes[s.key] = now
                try {
                    s.client.usersApi.authMeGet()
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    if ((ex as? ClientException)?.statusCode in listOf(401, 403) && current(s)) {
                        // The probe has its own clock; the normal connect policy owns the one reconnect.
                        // A refused account can cost two auth strikes (probe + reconnect), then waits 15 minutes.
                        connections.expireAndReconnect(s.current)
                    }
                }
            }
        }

        private fun trackEvents(
            store: RequestNotificationStore,
            items: List<RequestStatusItem>,
            scopeKey: String,
            confirmedGone: Set<Int>,
        ): RequestNotificationStore {
            val baselined = store.baselined.toMutableSet()
            val delivered = store.delivered.toMutableSet()
            // Includes legacy acknowledgements: an already dismissed partial season signature
            // suppresses later partial signatures for this request and quality after an upgrade.
            val deliveredPresentations = delivered.mapTo(mutableSetOf()) { it.requestPresentationKey() }
            val pending = store.pending.toMutableList()
            val unread = store.unread.toMutableSet()
            val seeded = store.seeded.toMutableSet()
            val downloads = store.downloadObserved.toMutableSet()
            for (item in items.filter { it.fresh }) {
                val id = item.request.id
                if (item.stage.terminal) {
                    downloads.remove(id)
                } else if (item.stage.downloadObserved) {
                    downloads.add(id)
                }
                val event = item.eventKey()
                val presentation = event?.requestPresentationKey()
                if ((!store.initialized || id in store.awaitingBaseline) && id !in seeded) {
                    if (event != null) {
                        delivered.add(event)
                        deliveredPresentations.add(event.requestPresentationKey())
                    }
                } else if (event != null && presentation != null) {
                    if (presentation in deliveredPresentations) {
                        pending.removeAll { it.presentationKey() == presentation }
                    } else {
                        val existing = pending.indexOfFirst { it.presentationKey() == presentation }
                        if (existing >= 0) {
                            // Keep one pending milestone current without restarting an on-screen chip.
                            pending[existing] = RequestEvent(event, id, scopeKey)
                        } else {
                            pending.removeAll { it.requestId == id }
                            if (store.enabled) {
                                pending.add(RequestEvent(event, id, scopeKey))
                            } else {
                                delivered.add(event)
                                deliveredPresentations.add(presentation)
                            }
                            if (item.stage.ready && !myRequestsVisible) unread.add(id)
                        }
                    }
                }
                baselined.add(id)
                seeded.remove(id)
            }
            val byId = items.associateBy { it.request.id }
            pending.removeAll { event ->
                byId[event.requestId]?.let {
                    it.fresh &&
                        it.eventKey()?.requestPresentationKey() != event.presentationKey()
                } ==
                    true ||
                    event.requestId in confirmedGone
            }
            return store.copy(
                initialized = true,
                awaitingBaseline =
                    (store.awaitingBaseline + if (!store.initialized) items.map { it.request.id } else emptyList())
                        .filterNot { id ->
                            items.any {
                                it.request.id ==
                                    id &&
                                    it.fresh
                            }
                        }.toSet() -
                        confirmedGone,
                baselined = baselined - confirmedGone,
                seeded = seeded - confirmedGone,
                delivered = delivered,
                pending = pending,
                unread =
                    unread
                        .filter { id ->
                            id !in
                                confirmedGone &&
                                byId[id]?.let { !it.fresh || it.stage.ready } != false
                        }.toSet(),
                downloadObserved = downloads - confirmedGone,
            )
        }

        suspend fun seed(
            request: MediaRequest,
            expectedScope: String?,
            metadata: com.github.damontecres.wholphin.data.model.DiscoverItem? = null,
            updated: Boolean = false,
        ) = mutex.withLock {
            val s = session ?: return@withLock
            if (!current(s) || s.key != expectedScope || request.requestedBy?.id != s.current.config.id) return@withLock
            val stage = deriveRequestStage(request)
            val store =
                _state.value.notifications.let {
                    it.copy(
                        seeded = it.seeded + request.id,
                        baselined = it.baselined - request.id,
                        downloadObserved =
                            if (stage.downloadObserved) {
                                it.downloadObserved +
                                    request.id
                            } else {
                                it.downloadObserved
                            },
                    )
                }
            keyValue.save(s.key, store)
            if (current(s)) {
                val item = RequestStatusItem(request, stage, metadata)
                val submission = RequestSubmission(item, updated)
                revision++
                lastFullSyncAtMs = 0L
                _state.update {
                    it.copy(
                        items = listOf(item) + it.items.filterNot { it.request.id == request.id },
                        notifications = store,
                        submission = submission,
                        preview = emptyList(),
                    )
                }
                syncProgressPollingFlag()
            }
            progress.refresh()
            refresh()
        }

        fun clearSubmission(submission: RequestSubmission) {
            _state.update { if (it.submission === submission) it.copy(submission = null) else it }
        }

        /** Resolve a missing library link only on Watch now, retaining the captured account and quality. */
        suspend fun libraryItemId(
            id: Int,
            expectedScope: String?,
        ): java.util.UUID? {
            val (s, row) =
                mutex.withLock {
                    val s = session ?: return null
                    val row = _state.value.items.firstOrNull { it.request.id == id } ?: return null
                    if (!current(s) || s.key != expectedScope || row.request.requestedBy?.id != s.current.config.id) return null
                    s to row
                }
            row.jellyfinId?.let { return if (current(s)) it else null }
            val tmdb = row.request.media?.tmdbId ?: return null
            val media =
                if (row.request.type == "tv") {
                    val details = s.client.tvApi.tvTvIdGet(tmdb)
                    if (details.id != tmdb) return null
                    details.mediaInfo
                } else {
                    val details = s.client.moviesApi.movieMovieIdGet(tmdb)
                    if (details.id != tmdb) return null
                    details.mediaInfo
                }
            if (!current(s)) return null
            val latest = _state.value.items.firstOrNull { it.request.id == id } ?: return null
            if (latest.request.requestedBy?.id != row.request.requestedBy?.id ||
                latest.request.media?.tmdbId != tmdb || latest.request.type != row.request.type ||
                (latest.request.is4k == true) != (row.request.is4k == true)
            ) {
                return null
            }
            return media?.jellyfinId(row.request.is4k == true)
        }

        fun loadMetadata(id: Int) {
            val existingSession = session ?: return
            val initialState = _state.value
            val initialRow = initialState.items.ifEmpty { initialState.preview }.firstOrNull { it.request.id == id } ?: return
            val initialType = initialRow.request.type ?: return
            val initialTmdb = initialRow.request.media?.tmdbId ?: return
            val initialKey: Pair<String?, Int> = initialType to initialTmdb
            val initialRecheck =
                initialRow.stage.kind == RequestStageKind.UNRELEASED && initialKey !in availabilityCheckedThisSession
            if (initialRow.item != null && !initialRecheck && metadataCache.containsKey(initialKey)) {
                return
            }
            if (!current(existingSession)) return
            scope.launch(WholphinDispatchers.IO) {
                val s = session ?: return@launch
                val currentState = _state.value
                val row = currentState.items.ifEmpty { currentState.preview }.firstOrNull { it.request.id == id } ?: return@launch
                val type = row.request.type ?: return@launch
                val tmdb = row.request.media?.tmdbId ?: return@launch
                val cacheKey: Pair<String?, Int> = type to tmdb
                val needsReleaseRecheck =
                    row.stage.kind == RequestStageKind.UNRELEASED && cacheKey !in availabilityCheckedThisSession
                if ((row.item != null && !needsReleaseRecheck && metadataCache.containsKey(cacheKey)) || !metadataInFlight.add(id)) {
                    return@launch
                }
                try {
                    loadDiskMetadataIfNeeded()
                    val existingCached = if (!needsReleaseRecheck) cachedMetadataFor(row.request, s.current) else null
                    val metadata =
                        existingCached ?: metadataSemaphore.withPermit {
                            if (!current(s)) return@launch
                            if (type == "tv") {
                                val tv = s.client.tvApi.tvTvIdGet(tmdb)
                                val item = service.createDiscoverItem(tv)
                                diskMetadata[type to tmdb] =
                                    SavedMetadataEntry(
                                        type = type,
                                        tmdbId = tmdb,
                                        title = item.title,
                                        posterPath = tv.posterPath,
                                        releaseDate = item.releaseDate?.toString(),
                                        availabilityDate = null,
                                        cachedAt = System.currentTimeMillis(),
                                    )
                                scheduleMetadataDiskSave()
                                item to null
                            } else {
                                val movie = s.client.moviesApi.movieMovieIdGet(tmdb)
                                val regions = movie.releases?.results.orEmpty()
                                val region =
                                    regions.firstOrNull {
                                        it.iso31661 ==
                                            java.util.Locale
                                                .getDefault()
                                                .country
                                    }
                                        ?: regions.firstOrNull { it.iso31661 == "US" } ?: regions.firstOrNull()
                                val date =
                                    region
                                        ?.releaseDates
                                        .orEmpty()
                                        .filter { it.type in listOf(4, 5) }
                                        .mapNotNull { runCatching { LocalDate.parse(it.releaseDate?.take(10)) }.getOrNull() }
                                        .minOrNull()
                                val item = service.createDiscoverItem(movie)
                                val avail = date ?: item.releaseDate
                                diskMetadata[type to tmdb] =
                                    SavedMetadataEntry(
                                        type = type,
                                        tmdbId = tmdb,
                                        title = item.title,
                                        posterPath = movie.posterPath,
                                        releaseDate = item.releaseDate?.toString(),
                                        availabilityDate = avail?.toString(),
                                        cachedAt = System.currentTimeMillis(),
                                    )
                                scheduleMetadataDiskSave()
                                availabilityCheckedThisSession.add(cacheKey)
                                item to avail
                            }
                        }
                    val (item, availabilityDate) = metadata
                    if (current(s)) {
                        metadataCache[cacheKey] = metadata
                        enqueueMetadataUpdate(s, id, item, availabilityDate)
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (_: Exception) {
                    // A missing title never hides a request or stops another row.
                } finally {
                    metadataInFlight.remove(id)
                }
            }
        }

        private fun enqueueMetadataUpdate(
            s: Session,
            id: Int,
            item: DiscoverItem,
            availabilityDate: LocalDate?,
        ) {
            synchronized(pendingMetadataLock) {
                pendingMetadata[id] = PendingMetadata(id, item, availabilityDate)
                if (metadataFlushJob?.isActive != true) {
                    metadataFlushJob =
                        scope.launch(WholphinDispatchers.IO) {
                            delay(METADATA_BATCH_MS)
                            flushMetadataUpdates(s)
                        }
                }
            }
        }

        private suspend fun flushMetadataUpdates(s: Session) {
            val batch =
                synchronized(pendingMetadataLock) {
                    if (pendingMetadata.isEmpty()) return
                    val copy = pendingMetadata.toMap()
                    pendingMetadata.clear()
                    copy
                }
            mutex.withLock {
                if (!current(s)) return
                _state.update { st ->
                    st.copy(
                        preview =
                            st.preview.map { row ->
                                val hit = batch[row.request.id]
                                if (hit != null) row.copy(item = hit.item, availabilityDate = hit.availabilityDate) else row
                            },
                        items =
                            st.items.map { row ->
                                val hit = batch[row.request.id]
                                if (hit != null) {
                                    row.copy(
                                        item = hit.item,
                                        availabilityDate = hit.availabilityDate,
                                        stage =
                                            if (row.fresh) {
                                                deriveRequestStage(
                                                    row.request,
                                                    hit.availabilityDate,
                                                    row.stage.downloadObserved || row.request.id in st.notifications.downloadObserved,
                                                )
                                            } else {
                                                row.stage
                                            },
                                    )
                                } else {
                                    row
                                }
                            },
                    )
                }
            }
        }

        fun markOpened(
            requestId: Int? = null,
            dispatched: Boolean = false,
        ): Job {
            val live = session?.takeIf(::current)
            if (live != null) {
                val st = _state.value
                val unread = st.notifications.unread
                val nothingToClear = if (requestId == null) unread.isEmpty() else requestId !in unread
                if (nothingToClear && !st.loading) {
                    return Job().apply { complete() }
                }
            }
            return changeStore(start = if (dispatched) CoroutineStart.DEFAULT else CoroutineStart.UNDISPATCHED) {
                it.copy(
                    unread =
                        if (requestId ==
                            null
                        ) {
                            emptySet()
                        } else {
                            it.unread - requestId
                        },
                )
            }
        }

        fun setNotificationsEnabled(enabled: Boolean) =
            changeStore {
                it.copy(
                    enabled = enabled,
                    delivered =
                        if (enabled) {
                            it.delivered
                        } else {
                            it.delivered +
                                it.pending.map { e ->
                                    e.key
                                }
                        },
                    pending = if (enabled) it.pending else emptyList(),
                )
            }

        fun delivered(events: List<RequestEvent>) =
            changeStore(events.firstOrNull()?.scopeKey) { store ->
                val presentations = events.mapTo(mutableSetOf()) { it.presentationKey() }
                val acknowledged = events.map { it.key } + store.pending.filter { it.presentationKey() in presentations }.map { it.key }
                store.copy(
                    delivered = store.delivered + acknowledged,
                    pending =
                        store.pending.filterNot {
                            it.presentationKey() in
                                presentations
                        },
                )
            }

        private suspend fun readStore(key: String): RequestNotificationStore =
            try {
                keyValue.get(key, RequestNotificationStore()).first()
            } catch (ex: CancellationException) {
                throw ex
            } catch (_: Exception) {
                RequestNotificationStore()
            }

        private fun changeStore(
            requestedKey: String? = null,
            start: CoroutineStart = CoroutineStart.UNDISPATCHED,
            update: (RequestNotificationStore) -> RequestNotificationStore,
        ): Job {
            val key = requestedKey ?: session?.key ?: _state.value.scope ?: return Job().apply { complete() }
            return scope.launch(start = start) {
                mutex.withLock {
                    val live = session?.takeIf { it.key == key && current(it) }
                    val base = if (live != null) _state.value.notifications else readStore(key)
                    val next = update(base)
                    if (next != base) keyValue.save(key, next)
                    if (live != null && current(live)) _state.update { it.copy(notifications = next) }
                }
            }
        }

        private suspend fun forgetLocked(
            id: Int,
            key: String,
        ) {
            val live = session?.takeIf { it.key == key && current(it) }
            val base = if (live != null) _state.value.notifications else readStore(key)
            val next =
                base.copy(
                    baselined = base.baselined - id,
                    seeded = base.seeded - id,
                    downloadObserved = base.downloadObserved - id,
                    awaitingBaseline = base.awaitingBaseline - id,
                    unread = base.unread - id,
                    pending = base.pending.filterNot { it.requestId == id },
                )
            keyValue.save(key, next)
            if (live != null && current(live)) {
                revision++
                lastFullSyncAtMs = 0L
                missing.remove(id)
                progress.forget(id)
                progress.refresh()
                val remaining = _state.value.items.filterNot { row -> row.request.id == id }
                _state.update { it.copy(items = remaining, notifications = next) }
                syncProgressPollingFlag()
                saveSnapshotAsync(live.key, live.current.user.jellyfinUserRowId, remaining)
            }
        }

        suspend fun forget(
            id: Int,
            expectedScope: String?,
        ) = mutex.withLock {
            if (expectedScope != null) forgetLocked(id, expectedScope)
            refresh()
        }

        /**
         * Cancels the member's own unfinished request (owner 2026-11-03: long-press on the Activity
         * queue). The progress service does it, since members' requests are approved automatically
         * and Seerr won't let them delete those; it also stops the downloads. Without the progress
         * service only a request still waiting for approval can be cancelled, through Seerr. The
         * network call runs outside the lock so refreshes carry on meanwhile.
         */
        suspend fun cancel(id: Int): CancelResult {
            val (s, item) =
                mutex.withLock {
                    val s = session ?: return CancelResult.FAILED
                    val item = _state.value.items.firstOrNull { it.request.id == id } ?: return CancelResult.GONE
                    if (!current(s)) return CancelResult.FAILED
                    if (!canCancel(item)) return if (item.stage.ready) CancelResult.FINISHED else CancelResult.FAILED
                    s to item
                }
            val result =
                progress.cancel(id) ?: if (item.request.status == 1) {
                    try {
                        s.client.requestApi.requestRequestIdDelete(id.toString())
                        CancelResult.CANCELLED
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (_: Exception) {
                        CancelResult.FAILED
                    }
                } else {
                    CancelResult.FAILED
                }
            mutex.withLock {
                if (result == CancelResult.CANCELLED || result == CancelResult.GONE) {
                    if (current(s)) forgetLocked(id, s.key)
                }
                refresh()
            }
            return result
        }

        /** The member's own request that isn't ready to watch yet (pending, approved or failed) */
        fun canCancel(item: RequestStatusItem): Boolean {
            val user = session?.current?.config ?: return false
            if (!item.fresh && item.stage.kind == RequestStageKind.CHECKING) return false
            val request = item.request
            return request.requestedBy?.id == user.id && !item.stage.ready && request.status in setOf(1, 2, 4) &&
                (user.hasPermission(SeerrPermission.REQUEST) || user.hasPermission(SeerrPermission.MANAGE_REQUESTS))
        }
    }
