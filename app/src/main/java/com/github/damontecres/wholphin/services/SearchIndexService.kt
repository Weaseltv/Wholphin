package com.github.damontecres.wholphin.services

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.services.hilt.IoCoroutineScope
import com.github.damontecres.wholphin.util.DeviceMemory
import com.github.damontecres.wholphin.util.FuzzySearch
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.UserPolicy
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.jellyfin.sdk.model.serializer.UUIDSerializer
import timber.log.Timber
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.hours

/**
 * The titles Search matches fuzzily ([FuzzySearch]): every movie, show and collection the member
 * can see, one index per server and member, holding only names (owner, 2026-10-16). About 12,000
 * titles take a few seconds to fetch, so the index is kept in memory and in the app's cache
 * directory. A saved copy is used straight away and refreshed in the background once it's older
 * than [REFRESH_AFTER]. Search warms it when it opens and never waits for it.
 */
@Singleton
class SearchIndexService
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val api: ApiClient,
        private val kidContentGuard: KidContentGuard,
        private val repository: ServerRepository,
        @param:IoCoroutineScope private val scope: CoroutineScope,
    ) {
        private val json = Json { ignoreUnknownKeys = true }
        private val lock = Mutex()
        internal var deviceMemory: () -> DeviceMemory = { DeviceMemory.of(context) }

        /** A member's titles of [types], fetched at [savedAt]. */
        class Index(
            val serverId: UUID,
            val userId: UUID,
            val types: Set<BaseItemKind>,
            val savedAt: Long,
            val entries: List<FuzzySearch.Entry>,
        ) {
            // Built once on the index worker. Row searches needn't scan the whole catalogue per type and edit.
            private val byType = if (PerfFeatures.search) entries.groupBy { it.type } else emptyMap()
            private val byTypeSet = java.util.concurrent.ConcurrentHashMap<Set<BaseItemKind>, List<FuzzySearch.Entry>>()

            internal fun entriesFor(types: List<BaseItemKind>): List<FuzzySearch.Entry> =
                when {
                    types.size == 1 && PerfFeatures.search -> {
                        byType[types.first()].orEmpty()
                    }

                    PerfFeatures.search && types.containsAll(byType.keys) -> {
                        entries
                    }

                    PerfFeatures.search -> {
                        val wanted = types.toSet()
                        byTypeSet[wanted] ?: entries.filter { it.type in wanted }.also { byTypeSet[wanted] = it }
                    }

                    else -> {
                        entries.filter { it.type in types }
                    }
                }

            /** Whether this is the member's index and has their titles of [types]. */
            fun holds(
                serverId: UUID,
                userId: UUID,
                types: Collection<BaseItemKind>,
            ): Boolean = this.serverId == serverId && this.userId == userId && this.types.containsAll(types)
        }

        @Serializable
        private data class SavedTitle(
            @Serializable(UUIDSerializer::class) val id: UUID,
            val name: String,
            val type: BaseItemKind,
            val year: Int? = null,
        )

        /** Keys are worked out again on reading, so a saved index follows any change to [FuzzySearch.searchKey]. */
        @Serializable
        private data class SavedIndex(
            val savedAt: Long,
            val types: Set<BaseItemKind>,
            val titles: List<SavedTitle>,
        )

        private val _index = MutableStateFlow<Index?>(null)

        /** The index for the member Search last warmed it for, once it's ready. */
        val index: StateFlow<Index?> = _index

        /** Whose titles, and of which types, the index holds or a fetch is for. */
        private data class IndexKey(
            val serverId: UUID,
            val userId: UUID,
            val types: Set<BaseItemKind>,
        ) {
            fun holds(other: IndexKey) = serverId == other.serverId && userId == other.userId && types.containsAll(other.types)
        }

        /** The session that owns the published index and any refresh. */
        private var member: SearchProfile? = null
        private var refresh: Job? = null
        private var refreshing: IndexKey? = null

        private class Prepared(
            val profile: SearchProfile,
            val policy: UserPolicy,
            val read: Deferred<Index?>,
        )

        private var prepared: Prepared? = null

        init {
            // Home can prepare a large index that is never consumed. Release it even when the
            // new profile never opens Search, and stop an earlier session's pending refresh.
            scope.launch {
                repository.sessionEpoch.collect {
                    lock.withLock { discardExpiredSession() }
                }
            }
            // A unit test's bare context has no callbacks
            runCatching {
                context.registerComponentCallbacks(
                    object : ComponentCallbacks2 {
                        override fun onTrimMemory(level: Int) {
                            // Leaving the app for a moment is not memory pressure
                            if (level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) releasePrepared()
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onLowMemory() = releasePrepared()

                        override fun onConfigurationChanged(newConfig: Configuration) = Unit
                    },
                )
            }
        }

        /** The system wants memory back: Search reads the saved file itself if it is opened later. */
        private fun releasePrepared() {
            scope.launch {
                lock.withLock {
                    // With a member, Search is already taking the copy over
                    if (member == null) {
                        prepared?.read?.cancel()
                        prepared = null
                    }
                }
            }
        }

        /** Called under lock. Read the latest epoch after waiting, since emissions may coalesce. */
        private fun discardExpiredSession() {
            val epoch = repository.sessionEpoch.value
            if (prepared != null && prepared?.profile?.epoch != epoch) {
                prepared?.read?.cancel()
                prepared = null
            }
            if (member != null && member?.epoch != epoch) {
                member = null
                refresh?.cancel()
                refresh = null
                refreshing = null
                _index.value = null
            }
        }

        private fun eligible(
            profile: SearchProfile,
            policy: UserPolicy,
        ): Boolean {
            if (!profile.current(repository)) return false
            val user = repository.currentUser ?: return false
            val dto = repository.currentUserDto ?: return false
            return user.policyState == PolicyState.ADULT && user.maxParentalRating == null && !user.accessToken.isNullOrBlank() &&
                dto.id == profile.userId && dto.policy == policy && !policy.isDisabled && policy.maxParentalRating == null &&
                (policy.enableAllFolders || !policy.enabledFolders.isNullOrEmpty())
        }

        /**
         * After the first adult Home refresh, prepare one saved copy privately. Only Search may publish or refresh it.
         * Not on 2 GB boxes, where a list Search may never need is worth less than the memory.
         */
        internal suspend fun prepare(
            profile: SearchProfile,
            policy: UserPolicy,
        ) {
            if (!PerfFeatures.search || deviceMemory() != DeviceMemory.ROOMY) return
            lock.withLock {
                discardExpiredSession()
                if (member != null || prepared?.profile == profile || !eligible(profile, policy)) return
                prepared?.read?.cancel()
                val trace = PerfTrace.token()
                val read =
                    scope.async {
                        if (!eligible(profile, policy)) return@async null
                        PerfTrace.stage("search_index_prepare", trace)
                        readSaved(profile.serverId, profile.userId, preparing = true)
                            ?.takeIf { eligible(profile, policy) }
                            ?.also { PerfTrace.stage("search_index_prepared", trace) }
                    }
                prepared = Prepared(profile, policy, read)
            }
        }

        /**
         * Make the member's index of [types] ready: load the saved copy if it isn't in memory, and fetch
         * it again in the background when there's none, it's older than [REFRESH_AFTER] or it lacks
         * one of [types].
         */
        fun warm(
            serverId: UUID,
            userId: UUID,
            types: Set<BaseItemKind>,
        ) {
            if (types.isEmpty()) return
            val trace = PerfTrace.token()
            val wanted = IndexKey(serverId, userId, types)
            val profile = SearchProfile(repository.sessionEpoch.value, serverId, userId)
            // Publish alongside session changes on Main. Disk reads and network refreshes stay on IO.
            scope.launch(WholphinDispatchers.Main.immediate) {
                val opening =
                    lock.withLock {
                        if (!profile.current(repository)) return@launch
                        discardExpiredSession()
                        member = profile
                        prepared?.takeIf { it.profile == profile && eligible(profile, it.policy) }
                    }
                // Join only this session's read. A switch can start its own Search without waiting on the old disk job.
                val ready = opening?.read?.await()
                lock.withLock {
                    if (!profile.current(repository)) return@withLock
                    prepared?.read?.cancel()
                    prepared = null
                    val current =
                        _index.value?.takeIf { it.serverId == serverId && it.userId == userId }
                            ?: run {
                                PerfTrace.stage("search_index_read", trace)
                                val loaded =
                                    if (opening != null && ready != null && eligible(profile, opening.policy)) {
                                        ready
                                    } else {
                                        withContext(WholphinDispatchers.IO) { readSaved(serverId, userId) }
                                    }
                                if (!profile.current(repository)) return@withLock
                                _index.value = loaded
                                PerfTrace.stage(if (loaded == null) "search_index_absent" else "search_index_loaded", trace)
                                loaded
                            }
                    if (current != null &&
                        current.holds(serverId, userId, types) &&
                        age(current.savedAt) < REFRESH_AFTER.inWholeMilliseconds
                    ) {
                        return@withLock
                    }
                    // A fetch already under way for these types will do
                    if (refresh?.isActive == true && refreshing?.holds(wanted) == true) return@withLock
                    refresh?.cancel()
                    refreshing = wanted
                    refresh = scope.launch { fetchAndSave(wanted, profile, trace) }
                }
            }
        }

        private suspend fun fetchAndSave(
            wanted: IndexKey,
            profile: SearchProfile,
            trace: Long?,
        ) {
            try {
                val started = System.currentTimeMillis()
                // Kid content rules (review round 1): built only from a response made for this member's session, and
                // kept only while it is still the current one
                val session = kidContentGuard.sessionOf(api)
                if (session != null && session.userId != wanted.userId) return
                PerfTrace.stage("search_index_fetch", trace)
                val response =
                    GetItemsRequestHandler
                        .execute(
                            api,
                            GetItemsRequest(
                                userId = wanted.userId,
                                recursive = true,
                                includeItemTypes = wanted.types.toList(),
                                enableImages = false,
                                enableUserData = false,
                                enableTotalRecordCount = false,
                                sortBy = listOf(ItemSortBy.SORT_NAME),
                            ),
                        )
                if (session != null && !session.made(kidContentGuard.sessionOf(response.headers))) return
                currentCoroutineContext().ensureActive()
                PerfTrace.stage("search_index_response", trace)
                val items = response.content.items
                val titles =
                    items.mapNotNull { item ->
                        val name = item.name?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        SavedTitle(item.id, name, item.type, item.productionYear)
                    }
                val saved = SavedIndex(System.currentTimeMillis(), wanted.types, titles)
                val index = toIndex(wanted.serverId, wanted.userId, saved)
                if (session != null && kidContentGuard.sessionOf(api) != session) return
                lock.withLock {
                    currentCoroutineContext().ensureActive()
                    if (member != profile || !profile.current(repository)) return
                    _index.value = index
                    PerfTrace.stage("search_index_built", trace)
                }
                Timber.d("Search index: %s titles in %s ms", titles.size, System.currentTimeMillis() - started)
                // Keep the last complete index across interrupted writes. A concurrent refresh
                // or a new profile may supersede this answer while it is being serialized.
                val target = file(wanted.serverId, wanted.userId)
                val directory = requireNotNull(target.parentFile)
                directory.mkdirs()
                // A process kill can leave a partial index. Only retire abandoned writes, so a
                // second profile's concurrent refresh keeps its temporary file.
                val cutoff = System.currentTimeMillis() - TEMP_RETENTION.inWholeMilliseconds
                directory
                    .listFiles { _, name -> name.startsWith("titles-") && name.endsWith(".tmp") }
                    ?.forEach { if (it.isFile && it.lastModified() in 1L until cutoff) it.delete() }
                val pending = File.createTempFile("titles-", ".tmp", directory)
                try {
                    pending.writeText(json.encodeToString(saved))
                    lock.withLock {
                        currentCoroutineContext().ensureActive()
                        if (member != profile || !profile.current(repository) || _index.value !== index) return
                        if (pending.renameTo(target)) {
                            PerfTrace.stage("search_index_saved", trace)
                        } else {
                            Timber.w("Couldn't replace the search index")
                        }
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.w(ex, "Couldn't save the search index")
                } finally {
                    pending.delete()
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                // Search carries on with the server's results alone
                Timber.w(ex, "Couldn't fetch the search index")
            }
        }

        private fun readSaved(
            serverId: UUID,
            userId: UUID,
            preparing: Boolean = false,
        ): Index? =
            runCatching {
                file(serverId, userId)
                    .takeIf { if (preparing) it.length() in 1L..MAX_PREPARE_BYTES else it.exists() }
                    ?.readText()
                    ?.let { json.decodeFromString<SavedIndex>(it) }
                    ?.let { toIndex(serverId, userId, it) }
            }.onFailure { Timber.w(it, "Couldn't read the search index") }
                .getOrNull()

        private fun toIndex(
            serverId: UUID,
            userId: UUID,
            saved: SavedIndex,
        ) = Index(
            serverId = serverId,
            userId = userId,
            types = saved.types,
            savedAt = saved.savedAt,
            entries = saved.titles.map { FuzzySearch.Entry(it.id, it.name, it.type, it.year) },
        )

        private fun age(time: Long) = System.currentTimeMillis() - time

        private fun file(
            serverId: UUID,
            userId: UUID,
        ) = File(context.cacheDir, "search-index/${serverId}_$userId.json")

        companion object {
            private const val MAX_PREPARE_BYTES = 4L * 1024 * 1024
            private val REFRESH_AFTER = 6.hours
            private val TEMP_RETENTION = 24.hours
        }
    }
