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
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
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
 * Saved dates miss what was played on other devices, so Home asks for them again afterwards ([recheckSaved]).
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

        /** The saved dates handed out since the app started, until [recheckSaved] has asked the server for them */
        private val unchecked = ConcurrentHashMap<SeriesItemId, UncheckedDate>()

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
            diskEntries[entryKey(seriesId, itemId)] = PersistedEntry(toSavedMillis(rawLastPlayed), System.currentTimeMillis())
            schedulePersist(owner)
        }

        private fun toSavedMillis(rawLastPlayed: LocalDateTime): Long =
            if (rawLastPlayed == LocalDateTime.MIN) {
                NO_DATE_SENTINEL
            } else {
                rawLastPlayed.toInstant(ZoneOffset.UTC).toEpochMilli()
            }

        private fun removeSeriesFromDisk(seriesId: UUID) {
            val prefix = "${seriesId}_"
            val removed = diskEntries.keys.removeIf { it.startsWith(prefix) }
            val owner = loadedOwner
            if (removed && owner != null && currentOwner() == owner) {
                schedulePersist(owner)
            }
        }

        private suspend fun fetchRawLastPlayed(
            seriesId: UUID,
            itemId: UUID,
        ): LocalDateTime =
            GetEpisodesRequestHandler
                .execute(
                    api,
                    GetEpisodesRequest(
                        seriesId = seriesId,
                        adjacentTo = itemId,
                        limit = 1,
                    ),
                ).content.items
                .firstOrNull()
                ?.userData
                ?.lastPlayedDate ?: LocalDateTime.MIN

        private fun getLastPlayed(
            seriesId: UUID,
            item: BaseItem,
            owner: CacheOwner?,
        ): Deferred<LocalDateTime> =
            scope.async(WholphinDispatchers.IO) {
                val premiereDate = item.data.premiereDate
                try {
                    val result = fetchRawLastPlayed(seriesId, item.id)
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
                val key = SeriesItemId(owner, seriesId, item.id)
                return@withContext datePlayedCache
                    .get(key) {
                        val persisted =
                            if (owner != null && loadedOwner == owner) {
                                diskEntries[entryKey(seriesId, item.id)]?.takeIf {
                                    System.currentTimeMillis() - it.cachedAt in 0L until DISK_TTL_MS
                                }
                            } else {
                                null
                            }
                        if (persisted != null) {
                            unchecked[key] = UncheckedDate(persisted.epochMillis, item.data.premiereDate)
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
         * Asks the server for the current user's dates that came from the last app start's saved copy, a few at a
         * time. A date that can't be read stays as it is and is asked for again next time.
         *
         * @return whether any of them had changed, so the row they ordered may be out of order
         */
        suspend fun recheckSaved(): Boolean =
            withContext(WholphinDispatchers.IO) {
                val owner = currentOwner() ?: return@withContext false
                val semaphore = Semaphore(2)
                unchecked.entries
                    .filter { it.key.owner == owner }
                    .map { (key, saved) ->
                        async {
                            val raw =
                                try {
                                    semaphore.withPermit { fetchRawLastPlayed(key.seriesId, key.itemId) }
                                } catch (ex: CancellationException) {
                                    throw ex
                                } catch (ex: Exception) {
                                    Timber.w(ex, "Couldn't recheck series=%s", key.seriesId)
                                    return@async false
                                }
                            // Gone when it was played, or the profile changed, while this was asked
                            if (currentOwner() != owner || !unchecked.remove(key, saved)) return@async false
                            recordDiskEntry(owner, key.seriesId, key.itemId, raw)
                            if (toSavedMillis(raw) == saved.epochMillis) return@async false
                            val premiereDate = saved.premiereDate
                            datePlayedCache.put(
                                key,
                                CompletableDeferred(if (premiereDate != null && raw.isBefore(premiereDate)) premiereDate else raw),
                            )
                            true
                        }
                    }.awaitAll()
                    .any { it }
            }

        private fun forgetSeries(seriesId: UUID) {
            unchecked.keys.removeIf { it.seriesId == seriesId }
            datePlayedCache.asMap().keys.removeIf { it.seriesId == seriesId }
            removeSeriesFromDisk(seriesId)
        }

        /**
         * Remove the cached last date played for the given item's series
         *
         * Used for when a user plays this item
         */
        fun invalidate(item: BaseItem) {
            item.data.seriesId?.let { seriesId ->
                Timber.d("Invalidating %s", seriesId)
                forgetSeries(seriesId)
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
                forgetSeries(seriesId)
            }
        }

        fun invalidateAll() {
            Timber.d("invalidateAll")
            writeJob?.cancel()
            writeJob = null
            unchecked.clear()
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

private data class CacheOwner(
    val serverId: UUID,
    val userId: UUID,
    val rowId: Int,
)

/** A saved date as it was handed out, and the item's premiere date to resolve a new one with */
private data class UncheckedDate(
    val epochMillis: Long,
    val premiereDate: LocalDateTime?,
)

private data class SeriesItemId(
    val owner: CacheOwner?,
    val seriesId: UUID,
    val itemId: UUID,
)
