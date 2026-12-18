package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.data.RememberedTabDao
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.RememberedTab
import com.github.damontecres.wholphin.util.WholphinDispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RememberedTabService
    @Inject
    constructor(
        private val serverRepository: ServerRepository,
        private val rememberedTabDao: RememberedTabDao,
    ) {
        /** Cached tab indices by `(userRowId, itemId)`; [NO_TAB] records a known Room miss. */
        private val cache = ConcurrentHashMap<Pair<Int, String>, Int>()

        /** Whether `(userRowId, itemId)` is already cached in memory (hit or known miss). */
        fun hasCached(
            userRowId: Int,
            itemId: String,
        ): Boolean = cache.containsKey(userRowId to itemId)

        /** Synchronous memory lookup for `(userRowId, itemId)`; null on miss or when no tab was saved. */
        fun getCached(
            userRowId: Int,
            itemId: String,
        ): Int? = cache[userRowId to itemId]?.takeIf { it >= 0 }

        /** Synchronous lookup for the current signed-in user; returns `Pair(hit, value)`. */
        internal fun getCachedForCurrentUser(itemId: String): Pair<Boolean, Int?> {
            val userRowId = serverRepository.currentUser?.rowId ?: return false to null
            val stored = cache[userRowId to itemId] ?: return false to null
            return true to stored.takeIf { it >= 0 }
        }

        /** Pre-warms remembered tab entries for [userRowId] and the given library [itemIds] on IO. */
        suspend fun warmUser(
            userRowId: Int,
            itemIds: Collection<String>,
        ) {
            if (itemIds.isEmpty()) return
            withContext(WholphinDispatchers.IO) {
                for (itemId in itemIds) {
                    val key = userRowId to itemId
                    if (!cache.containsKey(key)) {
                        val index = rememberedTabDao.getRememberedTab(userRowId, itemId)?.index ?: NO_TAB
                        cache.putIfAbsent(key, index)
                    }
                }
            }
        }

        fun clear() {
            cache.clear()
        }

        fun clearUser(userRowId: Int) {
            for (key in cache.keys.toList()) {
                if (key.first == userRowId) cache.remove(key)
            }
        }

        suspend fun getRememberedTab(itemId: String): Int? {
            val userId = serverRepository.currentUser?.rowId ?: return null
            val key = userId to itemId
            cache[key]?.let { return it.takeIf { idx -> idx >= 0 } }
            return withContext(WholphinDispatchers.IO) {
                val loaded = rememberedTabDao.getRememberedTab(userId, itemId)?.index
                val stored = loaded ?: NO_TAB
                val effective = cache.putIfAbsent(key, stored) ?: stored
                effective.takeIf { it >= 0 }
            }
        }

        suspend fun saveRememberedTab(
            itemId: String,
            tabIndex: Int,
        ) {
            val userId = serverRepository.currentUser?.rowId ?: return
            cache[userId to itemId] = tabIndex
            withContext(WholphinDispatchers.IO) {
                rememberedTabDao.save(RememberedTab(userId, itemId, tabIndex))
            }
        }

        private companion object {
            const val NO_TAB = -1
        }
    }
