package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.data.LibraryDisplayInfoDao
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.LibraryDisplayInfo
import com.github.damontecres.wholphin.services.hilt.IoCoroutineScope
import com.github.damontecres.wholphin.ui.toServerString
import com.github.damontecres.wholphin.util.WholphinDispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Thread-safe in-memory cache around [LibraryDisplayInfoDao] keyed by `(userRowId, itemId)`.
 *
 * Reads hit memory synchronously when warm ([getCached]) or populate the cache once on IO ([getItem]).
 * Writes update memory immediately and debounce Room persistence by [DEFAULT_DEBOUNCE_MS] ms
 * ([saveItemDebounced]), with [flush] to persist all pending writes on demand and [clear] on user
 * switch or logout.
 */
@Singleton
class LibraryDisplayInfoCache
    @Inject
    constructor(
        private val dao: LibraryDisplayInfoDao,
        @param:IoCoroutineScope private val scope: CoroutineScope,
    ) {
        internal var debounceMs: Long = DEFAULT_DEBOUNCE_MS

        private val cache = ConcurrentHashMap<Pair<Int, String>, LibraryDisplayInfo>()
        private val knownMissing = ConcurrentHashMap<Pair<Int, String>, Boolean>()
        private val pendingWrites = ConcurrentHashMap<Pair<Int, String>, LibraryDisplayInfo>()
        private val debounceJobs = ConcurrentHashMap<Pair<Int, String>, Job>()
        private val writeMutex = Mutex()

        /** Synchronous memory lookup; returns null on a cache miss without touching Room. */
        fun getCached(
            userRowId: Int,
            itemId: String,
        ): LibraryDisplayInfo? = cache[userRowId to itemId]

        fun getCached(
            userRowId: Int,
            itemId: UUID,
        ): LibraryDisplayInfo? = getCached(userRowId, itemId.toServerString())

        fun getCached(
            user: JellyfinUser,
            itemId: String,
        ): LibraryDisplayInfo? = getCached(user.rowId, itemId)

        fun getCached(
            user: JellyfinUser,
            itemId: UUID,
        ): LibraryDisplayInfo? = getCached(user.rowId, itemId.toServerString())

        /** Returns the cached value if known, otherwise reads Room on IO and populates the cache. */
        suspend fun getItem(
            user: JellyfinUser,
            itemId: String,
        ): LibraryDisplayInfo? = getItem(user.rowId, itemId)

        suspend fun getItem(
            user: JellyfinUser,
            itemId: UUID,
        ): LibraryDisplayInfo? = getItem(user.rowId, itemId.toServerString())

        suspend fun getItem(
            userRowId: Int,
            itemId: String,
        ): LibraryDisplayInfo? {
            val key = userRowId to itemId
            cache[key]?.let { return it }
            if (knownMissing.containsKey(key)) return null
            val loaded = withContext(WholphinDispatchers.IO) { dao.getItem(userRowId, itemId) }
            if (loaded != null) {
                // Keep any newer in-memory save that arrived while the Room read was in flight.
                return cache.putIfAbsent(key, loaded) ?: loaded
            }
            if (!cache.containsKey(key)) knownMissing[key] = true
            return cache[key]
        }

        /** Updates the in-memory cache synchronously and schedules a debounced Room write (300 ms). */
        fun saveItemDebounced(info: LibraryDisplayInfo) {
            val key = info.userId to info.itemId
            knownMissing.remove(key)
            cache[key] = info
            pendingWrites[key] = info
            val job =
                scope.launch {
                    delay(debounceMs)
                    persistKey(key)
                }
            debounceJobs.put(key, job)?.cancel()
        }

        /** Updates the in-memory cache synchronously and persists immediately to Room on IO. */
        suspend fun saveItem(info: LibraryDisplayInfo) {
            val key = info.userId to info.itemId
            knownMissing.remove(key)
            cache[key] = info
            debounceJobs.remove(key)?.cancel()
            pendingWrites[key] = info
            persistKey(key)
        }

        /** The app is leaving the screen and may be closed before a debounced write is due. */
        fun flushInBackground() {
            if (pendingWrites.isNotEmpty()) scope.launch { flush() }
        }

        /** Persists all pending debounced writes immediately on IO. */
        suspend fun flush() {
            val jobKeys = debounceJobs.keys.toList()
            for (key in jobKeys) {
                debounceJobs.remove(key)?.cancel()
            }
            val keys = pendingWrites.keys.toList()
            for (key in keys) {
                persistKey(key)
            }
        }

        /** Pre-warms the cache for all stored libraries of [userRowId]. */
        suspend fun warmUser(userRowId: Int) {
            val items = withContext(WholphinDispatchers.IO) { dao.getItems(userRowId) }
            for (item in items) {
                val key = item.userId to item.itemId
                knownMissing.remove(key)
                cache.putIfAbsent(key, item)
            }
        }

        /** Clears all cached entries and cancels pending debounced writes (call on user switch / logout). */
        fun clear() {
            val jobKeys = debounceJobs.keys.toList()
            for (key in jobKeys) {
                debounceJobs.remove(key)?.cancel()
            }
            pendingWrites.clear()
            cache.clear()
            knownMissing.clear()
        }

        /** Clears cached entries and pending writes belonging to [userRowId]. */
        fun clearUser(userRowId: Int) {
            for (key in debounceJobs.keys.toList()) {
                if (key.first == userRowId) debounceJobs.remove(key)?.cancel()
            }
            for (key in pendingWrites.keys.toList()) {
                if (key.first == userRowId) pendingWrites.remove(key)
            }
            for (key in cache.keys.toList()) {
                if (key.first == userRowId) cache.remove(key)
            }
            for (key in knownMissing.keys.toList()) {
                if (key.first == userRowId) knownMissing.remove(key)
            }
        }

        private suspend fun persistKey(key: Pair<Int, String>) {
            writeMutex.withLock {
                val info = pendingWrites.remove(key) ?: return
                try {
                    withContext(WholphinDispatchers.IO) { dao.saveItem(info) }
                } catch (e: CancellationException) {
                    pendingWrites.putIfAbsent(key, info)
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "Failed to save LibraryDisplayInfo user=%d item=%s", info.userId, info.itemId)
                }
            }
        }

        companion object {
            const val DEFAULT_DEBOUNCE_MS = 300L
        }
    }
