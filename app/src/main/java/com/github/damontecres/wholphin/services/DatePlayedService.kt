package com.github.damontecres.wholphin.services

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.preferences.AppPreference
import com.github.damontecres.wholphin.services.hilt.IoCoroutineScope
import com.github.damontecres.wholphin.ui.collectLatestIn
import com.github.damontecres.wholphin.util.GetEpisodesRequestHandler
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.google.common.cache.CacheBuilder
import dagger.hilt.android.qualifiers.ActivityContext
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.scopes.ActivityScoped
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.request.GetEpisodesRequest
import timber.log.Timber
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.hours

/**
 * Caches when media was lasted played. This is mostly used by the combined Continue Watching & Next Up home row.
 *
 * Persists a per-profile `(seriesId, itemId) -> lastPlayedMs` JSON map in `cacheDir` so cold starts avoid firing
 * 10-15 `adjacentTo` HTTP calls; cleared on logout/user switch and updated on invalidation/playback/new fetches.
 */
@Singleton
class DatePlayedService
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val api: ApiClient,
        private val serverRepository: ServerRepository,
        @param:IoCoroutineScope private val scope: CoroutineScope,
    ) {
        private data class CacheOwner(
            val serverId: UUID,
            val userId: UUID,
            val rowId: Int,
        )

        @Serializable
        private data class PersistedEntry(
            val epochMillis: Long,
            val cachedAt: Long,
        )

        private val datePlayedCache =
            CacheBuilder
                .newBuilder()
                .maximumSize(AppPreference.HomePageItems.max)
                .expireAfterWrite(2, TimeUnit.HOURS)
                .build<SeriesItemId, Deferred<LocalDateTime>>()

        private val diskMutex = Mutex()
        private val diskEntries = ConcurrentHashMap<String, PersistedEntry>()

        @Volatile
        private var loadedOwner: CacheOwner? = null

        @Volatile
        private var writeJob: Job? = null

        private fun currentOwner(): CacheOwner? =
            serverRepository.current.value?.let {
                CacheOwner(it.server.id, it.user.id, it.user.rowId)
            }

        private fun cacheFile(owner: CacheOwner): File =
            File(File(context.cacheDir, CACHE_DIR), "${owner.serverId}_${owner.userId}_${owner.rowId}.json")

        private fun entryKey(
            seriesId: UUID,
            itemId: UUID,
        ): String = "${seriesId}_$itemId"

        private suspend fun ensureDiskLoaded(owner: CacheOwner) {
            if (loadedOwner == owner) return
            diskMutex.withLock {
                if (loadedOwner == owner) return
                diskEntries.clear()
                val now = System.currentTimeMillis()
                try {
                    val file = cacheFile(owner)
                    if (file.exists()) {
                        val decoded = json.decodeFromString<Map<String, PersistedEntry>>(file.readText())
                        decoded.forEach { (k, v) ->
                            if (now - v.cachedAt in 0L until DISK_TTL_MS) {
                                diskEntries[k] = v
                            }
                        }
                    }
                } catch (ex: Exception) {
                    Timber.w(ex, "Couldn't read persisted date-played cache")
                }
                loadedOwner = owner
            }
        }

        private fun schedulePersist(owner: CacheOwner) {
            writeJob?.cancel()
            writeJob =
                scope.launch(WholphinDispatchers.IO) {
                    delay(PERSIST_DEBOUNCE_MS)
                    diskMutex.withLock {
                        if (loadedOwner != owner || currentOwner() != owner) return@withLock
                        try {
                            val now = System.currentTimeMillis()
                            val snapshot =
                                diskEntries.entries
                                    .filter { now - it.value.cachedAt in 0L until DISK_TTL_MS }
                                    .sortedByDescending { it.value.cachedAt }
                                    .take(AppPreference.HomePageItems.max.toInt())
                                    .associate { it.key to it.value }
                            val file = cacheFile(owner)
                            file.parentFile?.mkdirs()
                            val temp = File(file.parentFile, file.name + ".tmp")
                            temp.writeText(json.encodeToString(snapshot))
                            if (!temp.renameTo(file)) temp.delete()
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            Timber.w(ex, "Couldn't persist date-played cache")
                        }
                    }
                }
        }

        private fun recordDiskEntry(
            owner: CacheOwner?,
            seriesId: UUID,
            itemId: UUID,
            rawLastPlayed: LocalDateTime,
        ) {
            if (owner == null || loadedOwner != owner || currentOwner() != owner) return
            val millis =
                if (rawLastPlayed == LocalDateTime.MIN) {
                    NO_DATE_SENTINEL
                } else {
                    rawLastPlayed.toInstant(ZoneOffset.UTC).toEpochMilli()
                }
            diskEntries[entryKey(seriesId, itemId)] = PersistedEntry(millis, System.currentTimeMillis())
            schedulePersist(owner)
        }

        private fun removeSeriesFromDisk(seriesId: UUID) {
            val prefix = "${seriesId}_"
            val removed = diskEntries.keys.removeIf { it.startsWith(prefix) }
            val owner = loadedOwner
            if (removed && owner != null && currentOwner() == owner) {
                schedulePersist(owner)
            }
        }

        private fun getLastPlayed(
            seriesId: UUID,
            item: BaseItem,
            owner: CacheOwner?,
        ): Deferred<LocalDateTime> {
            val request =
                GetEpisodesRequest(
                    seriesId = seriesId,
                    adjacentTo = item.id,
                    limit = 1,
                )
            return scope.async(WholphinDispatchers.IO) {
                val premiereDate = item.data.premiereDate
                try {
                    val result =
                        GetEpisodesRequestHandler
                            .execute(
                                api,
                                request,
                            ).content.items
                            .firstOrNull()
                            ?.userData
                            ?.lastPlayedDate ?: LocalDateTime.MIN
                    recordDiskEntry(owner, seriesId, item.id, result)
                    if (premiereDate != null && result.isBefore(premiereDate)) {
                        premiereDate
                    } else {
                        result
                    }
                } catch (ex: InvalidStatusException) {
                    Timber.w(
                        "Error fetching series=%s, item=%s: %s",
                        seriesId,
                        item.id,
                        ex.localizedMessage,
                    )
                    LocalDateTime.MIN.coerceAtLeast(premiereDate ?: LocalDateTime.MIN)
                }
            }
        }

        /**
         * Get the logical timestamp when the item was last played.
         *
         * This is calculated using lastest of the actual last played timestamp of the item,
         * the previous episode's last played timestamp, and the episode's premiere date
         */
        suspend fun getLastPlayed(item: BaseItem): LocalDateTime? =
            withContext(WholphinDispatchers.IO) {
                val seriesId = item.data.seriesId ?: return@withContext null
                val owner = currentOwner()
                if (owner != null) {
                    ensureDiskLoaded(owner)
                }
                return@withContext datePlayedCache
                    .get(SeriesItemId(seriesId, item.id)) {
                        val persisted =
                            if (owner != null && loadedOwner == owner) {
                                diskEntries[entryKey(seriesId, item.id)]?.takeIf {
                                    System.currentTimeMillis() - it.cachedAt in 0L until DISK_TTL_MS
                                }
                            } else {
                                null
                            }
                        if (persisted != null) {
                            val raw =
                                if (persisted.epochMillis == NO_DATE_SENTINEL) {
                                    LocalDateTime.MIN
                                } else {
                                    LocalDateTime.ofInstant(Instant.ofEpochMilli(persisted.epochMillis), ZoneOffset.UTC)
                                }
                            val premiereDate = item.data.premiereDate
                            val resolved =
                                if (premiereDate != null && raw.isBefore(premiereDate)) premiereDate else raw
                            CompletableDeferred(resolved)
                        } else {
                            getLastPlayed(seriesId, item, owner)
                        }
                    }.await()
            }

        /**
         * Remove the cached last date played for the given item's series
         *
         * Used for when a user plays this item
         */
        fun invalidate(item: BaseItem) {
            item.data.seriesId?.let { seriesId ->
                Timber.d("Invalidating %s", seriesId)
                datePlayedCache.asMap().keys.removeIf { it.seriesId == seriesId }
                removeSeriesFromDisk(seriesId)
            }
        }

        /**
         * Remove the cached last data played for the given item or its series
         */
        suspend fun invalidate(itemId: UUID) {
            val seriesId =
                api.userLibraryApi.getItem(itemId = itemId).content.let {
                    if (it.type == BaseItemKind.SERIES) {
                        itemId
                    } else {
                        it.seriesId
                    }
                }
            if (seriesId != null) {
                Timber.d("Invalidating %s", seriesId)
                datePlayedCache.asMap().keys.removeIf { it.seriesId == seriesId }
                removeSeriesFromDisk(seriesId)
            }
        }

        fun invalidateAll() {
            Timber.d("invalidateAll")
            writeJob?.cancel()
            writeJob = null
            datePlayedCache.invalidateAll()
            diskEntries.clear()
            loadedOwner = null
        }

        internal fun clearForUser(
            serverId: UUID,
            userId: UUID,
            rowId: Int,
        ) {
            val target = CacheOwner(serverId, userId, rowId)
            if (loadedOwner == target) {
                invalidateAll()
            }
            scope.launch(WholphinDispatchers.IO) {
                diskMutex.withLock {
                    runCatching { cacheFile(target).delete() }
                }
            }
        }

        private companion object {
            private const val CACHE_DIR = "date-played"
            private const val NO_DATE_SENTINEL = Long.MIN_VALUE
            private const val PERSIST_DEBOUNCE_MS = 300L
            private val DISK_TTL_MS = 24.hours.inWholeMilliseconds
            private val json = Json { ignoreUnknownKeys = true }
        }
    }

/**
 * Invalidates the date played cache when switching away from a signed-in user or signing out
 */
@ActivityScoped
class DatePlayedInvalidationService
    @Inject
    constructor(
        @param:ActivityContext private val context: Context,
        private val serverRepository: ServerRepository,
        private val datePlayedService: DatePlayedService,
    ) {
        private val activity = (context as AppCompatActivity)
        private var lastOwner: Triple<UUID, UUID, Int>? = null

        init {
            serverRepository.current.collectLatestIn(activity.lifecycleScope) { current ->
                val nextOwner = current?.let { Triple(it.server.id, it.user.id, it.user.rowId) }
                val previous = lastOwner
                lastOwner = nextOwner
                if (previous != null && previous != nextOwner) {
                    datePlayedService.clearForUser(previous.first, previous.second, previous.third)
                    datePlayedService.invalidateAll()
                }
            }
        }
    }

private data class SeriesItemId(
    val seriesId: UUID,
    val itemId: UUID,
)
