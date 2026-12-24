package com.github.damontecres.wholphin.services

import android.content.Context
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.ui.components.isKidOrUnknown
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import timber.log.Timber
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * The member's streaming services ([StreamingCollections.fetch]), remembered for [KEEP] so that going back to Home
 * and opening Movies or TV Shows don't each ask the server for the same list again (owner, 2026-11-12: the request
 * was about a second of server work every time, and Home asked on every return).
 *
 * For verified adult Home loads (`forHome = true`), a small adult-only per-`(serverId, userId, profileRowId)`
 * inventory of known / non-empty streaming service IDs is kept in `cacheDir` for [DISK_TTL] (12 hours). When fresh,
 * Home runs a live query WITHOUT `ItemFields.CHILD_COUNT` (~250ms instead of ~2.6s) and probes inline only for any
 * newly added/rebuilt collection ID. Callers needing `childCount` (such as Collections) never treat a fast
 * `hasChildCounts = false` entry as carrying counts; [refreshChildCountsInBackground] populates counts in memory
 * and refreshes the adult-only inventory after Home finishes refreshing.
 *
 * Never read or written for a kid or unknown session: when `session?.rules != null`, live [StreamingCollections.fetch]
 * always runs and any stale disk entry for that user is purged.
 */
@Singleton
class StreamingServicesCache {
    private val context: Context?
    private val kidContentGuard: KidContentGuard
    private val serverRepository: ServerRepository?

    @Inject
    constructor(
        @ApplicationContext context: Context,
        kidContentGuard: KidContentGuard,
        serverRepository: ServerRepository,
    ) {
        this.context = context
        this.kidContentGuard = kidContentGuard
        this.serverRepository = serverRepository
    }

    internal constructor(
        kidContentGuard: KidContentGuard,
    ) {
        this.context = null
        this.kidContentGuard = kidContentGuard
        this.serverRepository = null
    }

    private class Kept(
        val userId: UUID,
        val session: KidContentGuard.Session?,
        /** Whether the answer has descriptions and tags, or only names ([StreamingCollections.fetch]'s namesOnly) */
        val full: Boolean,
        /** Whether each item carries server-computed [BaseItemDto.childCount]. */
        val hasChildCounts: Boolean,
        val fromDiskCounts: Boolean = false,
        val atMillis: Long,
        val services: List<BaseItemDto>,
    )

    private data class AdultIdentity(
        val serverId: UUID,
        val userId: UUID,
        val profileRowId: Int,
    )

    @Serializable
    private data class DiskInventory(
        val serverId: String,
        val userId: String,
        val profileRowId: Int,
        val savedAt: Long,
        val knownIds: List<String>,
        val nonEmptyIds: List<String>,
        val childCounts: Map<String, Int> = emptyMap(),
    )

    private val lock = Mutex()

    @Volatile
    private var kept: Kept? = null

    /** Exposed for tests */
    internal var clock: () -> Long = System::currentTimeMillis

    /**
     * The services [userId] can see, in the server's order.
     *
     * @param namesOnly for a caller that reads only each service's id and name; a remembered full answer serves it too
     */
    suspend fun get(
        api: ApiClient,
        userId: UUID,
        namesOnly: Boolean = false,
    ): List<BaseItemDto> = get(api, userId, namesOnly, forHome = false)

    /**
     * The services [userId] can see, in the server's order.
     *
     * @param forHome when true for a verified adult session, allows the fast live query without `CHILD_COUNT`
     *   backed by the 12-hour adult-only non-empty IDs cache (probing any unseen ID inline).
     */
    suspend fun get(
        api: ApiClient,
        userId: UUID,
        namesOnly: Boolean = false,
        forHome: Boolean,
    ): List<BaseItemDto> {
        val session = kidContentGuard.sessionOf(api)
        if (session?.rules != null) {
            kept = null
            val ctx = context
            val serverId =
                serverRepository
                    ?.current
                    ?.value
                    ?.server
                    ?.id
            if (ctx != null && serverId != null) {
                withContext(WholphinDispatchers.IO) { purgeUser(ctx, serverId, userId) }
            }
            return StreamingCollections.fetch(api, userId, namesOnly)
        }
        freshHit(userId, session, namesOnly, forHome)?.let { return it }
        // One at a time, so a second caller waits for the first one's answer instead of asking too
        return lock.withLock {
            freshHit(userId, session, namesOnly, forHome)?.let { return@withLock it }
            val adult = if (!PerfTrace.controlServiceCache) verifiedAdult(userId, session) else null
            if (forHome && !namesOnly && adult != null) {
                val disk = readDiskInventory(adult)
                if (disk != null && disk.nonEmptyOrdered.isNotEmpty()) {
                    val fastVisible = StreamingCollections.fetchByIds(api, userId, disk.nonEmptyOrdered)
                    if (fastVisible.isNotEmpty() &&
                        kidContentGuard.sessionOf(api) == session &&
                        verifiedAdult(userId, session) == adult
                    ) {
                        val hydratedCounts =
                            disk.childCounts.isNotEmpty() &&
                                fastVisible.all { dto -> disk.childCounts[dto.id] != null }
                        val services =
                            if (hydratedCounts) {
                                fastVisible.map { dto -> dto.copy(childCount = disk.childCounts[dto.id]) }
                            } else {
                                fastVisible
                            }
                        kept =
                            Kept(
                                userId = userId,
                                session = session,
                                full = true,
                                hasChildCounts = hydratedCounts,
                                fromDiskCounts = hydratedCounts,
                                atMillis = clock(),
                                services = services,
                            )
                        return@withLock services
                    }
                }
            }
            if (!forHome && namesOnly && adult != null) {
                val disk = readDiskInventory(adult)
                if (disk != null && disk.nonEmptyOrdered.isNotEmpty()) {
                    val counted = StreamingCollections.fetchChildCountsByIds(api, userId, disk.nonEmptyOrdered, namesOnly = true)
                    if (counted.isNotEmpty() &&
                        kidContentGuard.sessionOf(api) == session &&
                        verifiedAdult(userId, session) == adult
                    ) {
                        kept = Kept(userId, session, full = false, hasChildCounts = true, atMillis = clock(), services = counted)
                        val countMap = counted.mapNotNull { dto -> dto.childCount?.let { dto.id to it } }.toMap()
                        if (countMap.isNotEmpty()) {
                            // Only the services already known were asked about, so this must not keep the list any longer:
                            // it is asked for in full again [DISK_TTL] after the last time, which finds new ones
                            writeDiskInventory(adult, disk.knownIds, counted.map { it.id }, countMap, savedAt = disk.savedAt)
                        }
                        return@withLock counted
                    }
                }
            }
            val inventory = StreamingCollections.fetchWithInventory(api, userId, namesOnly)
            // Not an empty answer, and not one the session changed under
            if (inventory.visible.isNotEmpty() && kidContentGuard.sessionOf(api) == session) {
                kept = Kept(userId, session, full = !namesOnly, hasChildCounts = true, atMillis = clock(), services = inventory.visible)
                if (adult != null && verifiedAdult(userId, session) == adult) {
                    val counts = inventory.visible.mapNotNull { dto -> dto.childCount?.let { dto.id to it } }.toMap()
                    writeDiskInventory(adult, inventory.knownIds, inventory.visible.map { it.id }, counts)
                }
            }
            inventory.visible
        }
    }

    /**
     * Quietly refreshes `CHILD_COUNT` in memory (for Collections) and updates the adult-only
     * non-empty IDs cache on disk after Home finishes refreshing.
     */
    suspend fun refreshChildCountsInBackground(
        api: ApiClient,
        userId: UUID,
    ): Map<UUID, Int> {
        if (PerfTrace.controlServiceCache) return emptyMap()
        val session = kidContentGuard.sessionOf(api)
        val adult = verifiedAdult(userId, session) ?: return emptyMap()
        freshHit(userId, session, namesOnly = false, forHome = false)
            ?.takeIf { kept?.fromDiskCounts != true }
            ?.let { existing -> return existing.mapNotNull { dto -> dto.childCount?.let { dto.id to it } }.toMap() }
        return lock.withLock {
            freshHit(userId, session, namesOnly = false, forHome = false)
                ?.takeIf { kept?.fromDiskCounts != true }
                ?.let { existing -> return@withLock existing.mapNotNull { dto -> dto.childCount?.let { dto.id to it } }.toMap() }
            if (verifiedAdult(userId, session) != adult) return@withLock emptyMap()
            val inventory = StreamingCollections.fetchWithInventory(api, userId, namesOnly = false)
            if (inventory.visible.isNotEmpty() &&
                kidContentGuard.sessionOf(api) == session &&
                verifiedAdult(userId, session) == adult
            ) {
                kept = Kept(userId, session, full = true, hasChildCounts = true, atMillis = clock(), services = inventory.visible)
                val counts = inventory.visible.mapNotNull { dto -> dto.childCount?.let { dto.id to it } }.toMap()
                writeDiskInventory(adult, inventory.knownIds, inventory.visible.map { it.id }, counts)
                counts
            } else {
                emptyMap()
            }
        }
    }

    private fun freshHit(
        userId: UUID,
        session: KidContentGuard.Session?,
        namesOnly: Boolean,
        forHome: Boolean,
    ): List<BaseItemDto>? =
        kept
            ?.takeIf {
                it.userId == userId &&
                    it.session == session &&
                    (it.full || namesOnly) &&
                    (forHome || it.hasChildCounts) &&
                    clock() - it.atMillis in 0 until KEEP.inWholeMilliseconds
            }?.services

    private fun verifiedAdult(
        userId: UUID,
        session: KidContentGuard.Session?,
    ): AdultIdentity? {
        if (context == null || serverRepository == null) return null
        if (session?.rules != null) return null
        val current = serverRepository.current.value ?: return null
        val user = current.user
        val dto = serverRepository.currentUserDto ?: return null
        if (user.id != userId || dto.id != userId) return null
        if (isKidOrUnknown(user) || user.maxParentalRating != null) return null
        if (!SavedHome.permitsSnapshot(dto.policy)) return null
        if (session != null && session.userId != userId) return null
        return AdultIdentity(current.server.id, user.id, user.rowId)
    }

    private data class ParsedInventory(
        val knownIds: Set<UUID>,
        val nonEmptyOrdered: List<UUID>,
        val childCounts: Map<UUID, Int>,
        val savedAt: Long,
    )

    private suspend fun readDiskInventory(adult: AdultIdentity): ParsedInventory? {
        val ctx = context ?: return null
        val now = clock()
        return withContext(WholphinDispatchers.IO) {
            try {
                val file = file(ctx, adult.serverId, adult.userId)
                val text =
                    synchronized(fileLock) {
                        if (file.exists()) file.readText() else null
                    } ?: return@withContext null
                val saved = json.decodeFromString<DiskInventory>(text)
                if (saved.serverId != adult.serverId.toString() ||
                    saved.userId != adult.userId.toString() ||
                    saved.profileRowId != adult.profileRowId ||
                    now - saved.savedAt !in 0 until DISK_TTL.inWholeMilliseconds
                ) {
                    return@withContext null
                }
                val nonEmptyOrdered = saved.nonEmptyIds.mapNotNull { it.toUUIDOrNull() }.distinct()
                if (nonEmptyOrdered.isEmpty()) return@withContext null
                val known = saved.knownIds.mapNotNullTo(HashSet(nonEmptyOrdered)) { it.toUUIDOrNull() }
                val counts =
                    saved.childCounts.entries
                        .mapNotNull { (k, v) ->
                            k.toUUIDOrNull()?.let { it to v }
                        }.toMap()
                ParsedInventory(knownIds = known, nonEmptyOrdered = nonEmptyOrdered, childCounts = counts, savedAt = saved.savedAt)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Couldn't read cached streaming service IDs")
                null
            }
        }
    }

    private suspend fun writeDiskInventory(
        adult: AdultIdentity,
        knownIds: Set<UUID>,
        nonEmptyIds: Collection<UUID>,
        childCounts: Map<UUID, Int> = emptyMap(),
        savedAt: Long = clock(),
    ) {
        val ctx = context ?: return
        if (nonEmptyIds.isEmpty()) return
        val payload =
            DiskInventory(
                serverId = adult.serverId.toString(),
                userId = adult.userId.toString(),
                profileRowId = adult.profileRowId,
                savedAt = savedAt,
                knownIds = knownIds.map { it.toString() },
                nonEmptyIds = nonEmptyIds.map { it.toString() },
                childCounts = childCounts.mapKeys { it.key.toString() },
            )
        withContext(WholphinDispatchers.IO) {
            try {
                val encoded = json.encodeToString(payload)
                synchronized(fileLock) {
                    val current = serverRepository?.current?.value
                    if (current == null ||
                        current.server.id != adult.serverId ||
                        current.user.id != adult.userId ||
                        current.user.rowId != adult.profileRowId ||
                        isKidOrUnknown(current.user)
                    ) {
                        return@synchronized
                    }
                    val target = file(ctx, adult.serverId, adult.userId)
                    target.parentFile?.mkdirs()
                    val temp = File(target.parentFile, target.name + ".tmp")
                    temp.writeText(encoded)
                    if (!temp.renameTo(target)) temp.delete()
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Couldn't save streaming service IDs cache")
            }
        }
    }

    companion object {
        private val KEEP = 5.minutes
        private val DISK_TTL = 12.hours
        private val fileLock = Any()
        private val json = Json { ignoreUnknownKeys = true }

        private fun dir(context: Context) = File(context.cacheDir, "streaming-services")

        private fun file(
            context: Context,
            serverId: UUID,
            userId: UUID,
        ) = File(dir(context), "${serverId}_$userId.json")

        fun purgeUser(
            context: Context,
            serverId: UUID,
            userId: UUID,
        ) {
            runCatching {
                synchronized(fileLock) {
                    file(context, serverId, userId).delete()
                }
            }.onFailure { Timber.w(it, "Couldn't remove streaming services cache for user") }
        }

        fun purgeServer(
            context: Context,
            serverId: UUID,
        ) {
            runCatching {
                synchronized(fileLock) {
                    dir(context)
                        .listFiles { file -> file.name.startsWith("${serverId}_") }
                        ?.forEach { it.delete() }
                }
            }.onFailure { Timber.w(it, "Couldn't remove streaming services caches for server") }
        }
    }
}
