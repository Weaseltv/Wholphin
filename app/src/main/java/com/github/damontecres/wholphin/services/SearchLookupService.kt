package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.services.hilt.IoCoroutineScope
import com.github.damontecres.wholphin.ui.toBaseItems
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import com.github.damontecres.wholphin.util.GetPersonsHandler
import com.github.damontecres.wholphin.util.RequestHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.jellyfin.sdk.model.api.request.GetPersonsRequest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** The epoch changes even on a policy refresh or a switch away and back to the same member. */
internal data class SearchProfile(
    val epoch: Long,
    val serverId: UUID,
    val userId: UUID,
) {
    fun current(repository: ServerRepository): Boolean {
        if (epoch != repository.sessionEpoch.value) return false
        val user = repository.currentUser ?: return false
        return user.id == userId && user.serverId == serverId
    }
}

internal fun ServerRepository.searchProfile(): SearchProfile? {
    val epoch = sessionEpoch.value
    return currentUser?.let { SearchProfile(epoch, it.serverId, it.id) }
}

internal data class SearchPage(
    val items: List<BaseItem>,
    /** The server's count before the profile filter shortened this page. */
    val serverTotal: Int,
)

/** Share only live calls. A completed response is never a cache of permission to show an item. */
@Singleton
class SearchLookupService
    @Inject
    constructor(
        @param:IoCoroutineScope private val scope: CoroutineScope,
        private val api: ApiClient,
        private val repository: ServerRepository,
    ) {
        // Leave one slot available for a ranked ID lookup even on a page with many sections.
        private val all = Semaphore(4)
        private val terms = Semaphore(3)
        private val calls = mutableMapOf<Key, Call>()

        private data class Key(
            val profile: SearchProfile,
            val request: Any,
        )

        private class Call(
            val result: Deferred<SearchPage>,
            var readers: Int = 0,
        )

        internal suspend fun items(
            profile: SearchProfile,
            request: GetItemsRequest,
        ): SearchPage = lookup(profile, request, GetItemsRequestHandler, !request.ids.isNullOrEmpty())

        internal suspend fun persons(
            profile: SearchProfile,
            request: GetPersonsRequest,
        ): SearchPage = lookup(profile, request, GetPersonsHandler, false)

        private suspend fun <T : Any> lookup(
            profile: SearchProfile,
            request: T,
            handler: RequestHandler<T>,
            byId: Boolean,
        ): SearchPage {
            currentCoroutineContext().ensureActive()
            val trace = PerfTrace.token()
            val key = Key(profile, request)

            suspend fun fetch(): SearchPage =
                all.withPermit {
                    if (!profile.current(repository)) throw CancellationException()
                    PerfTrace.stage(if (byId) "search_ids_start" else "search_server_start", trace)
                    val response = handler.execute(api, request)
                    currentCoroutineContext().ensureActive()
                    if (!profile.current(repository)) throw CancellationException()
                    val page =
                        SearchPage(
                            response.toBaseItems(false),
                            response.content.totalRecordCount + (KidContentGuard.removedBy(response.headers) ?: 0),
                        )
                    PerfTrace.stage(if (byId) "search_ids_ready" else "search_server_ready", trace)
                    page
                }
            val (call, joined) =
                synchronized(calls) {
                    val running = calls[key]?.takeUnless { it.result.isCompleted }
                    val call =
                        running ?: Call(
                            scope.async(start = CoroutineStart.LAZY) {
                                if (byId) fetch() else terms.withPermit { fetch() }
                            },
                        ).also { calls[key] = it }
                    call.readers++
                    call to (running != null)
                }
            return try {
                PerfTrace.stage(if (joined) "search_joined" else "search_queued", trace)
                val page = call.result.await()
                currentCoroutineContext().ensureActive()
                if (!profile.current(repository)) throw CancellationException()
                page
            } finally {
                val last =
                    synchronized(calls) {
                        call.readers--
                        if (call.readers == 0 && calls[key] === call) calls.remove(key)
                        call.readers == 0
                    }
                if (last) call.result.cancel()
            }
        }
    }
