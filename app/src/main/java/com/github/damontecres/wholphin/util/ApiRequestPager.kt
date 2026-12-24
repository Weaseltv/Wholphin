package com.github.damontecres.wholphin.util

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.ui.DEFAULT_PAGE_SIZE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.Response
import org.jellyfin.sdk.api.client.extensions.genresApi
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.personsApi
import org.jellyfin.sdk.api.client.extensions.playlistsApi
import org.jellyfin.sdk.api.client.extensions.studiosApi
import org.jellyfin.sdk.api.client.extensions.suggestionsApi
import org.jellyfin.sdk.api.client.extensions.tvShowsApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDtoQueryResult
import org.jellyfin.sdk.model.api.request.GetEpisodesRequest
import org.jellyfin.sdk.model.api.request.GetGenresRequest
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.jellyfin.sdk.model.api.request.GetNextUpRequest
import org.jellyfin.sdk.model.api.request.GetPersonsRequest
import org.jellyfin.sdk.model.api.request.GetPlaylistItemsRequest
import org.jellyfin.sdk.model.api.request.GetResumeItemsRequest
import org.jellyfin.sdk.model.api.request.GetStudiosRequest
import org.jellyfin.sdk.model.api.request.GetSuggestionsRequest
import timber.log.Timber
import java.util.UUID

/**
 * A [RequestPager] for Jellyfin server queries
 */
class ApiRequestPager<T>(
    val api: ApiClient,
    val request: T,
    val requestHandler: RequestHandler<T>,
    scope: CoroutineScope,
    pageSize: Int = DEFAULT_PAGE_SIZE,
    cacheSize: Long = 8,
    private val useSeriesForPrimary: Boolean = false,
    private val transformItems: suspend (List<BaseItem>) -> List<BaseItem> = { it },
    readAheadPages: Int = 0,
) : RequestPager<BaseItem>(scope, pageSize, cacheSize, readAheadPages) {
    override suspend fun init(initialPosition: Int): ApiRequestPager<T> = super.init(initialPosition) as ApiRequestPager<T>

    override suspend fun fetchPage(
        pageNumber: Int,
        includeTotalCount: Boolean,
    ): QueryResult<BaseItem> {
        val newRequest =
            requestHandler.prepare(
                request,
                pageNumber * pageSize,
                pageSize,
                includeTotalCount,
            )
        val response = requestHandler.execute(api, newRequest)
        val result = response.content
        val data = mutableListOf<BaseItem>()
        result.items.forEach { data.add(BaseItem(it, useSeriesForPrimary)) }
        return QueryResult(transformItems(data), result.totalRecordCount, KidContentGuard.removedBy(response.headers))
    }

    suspend fun refreshItem(
        position: Int,
        itemId: UUID,
    ) {
        mutex.withLock {
            val item =
                api.userLibraryApi.getItem(itemId).content.let {
                    BaseItem.from(
                        it,
                        api,
                        useSeriesForPrimary,
                    )
                }
            val pageNumber = items.pageOf(position)
            val index = position - items.startOf(pageNumber)
            val page = cachedPages.getIfPresent(pageNumber)
            if (page != null && index in page.indices) {
                page[index] = transformItems(listOf(item)).first()
                cachedPages.put(pageNumber, page)
                items = items.withPages(cachedPages.asMap())
            }
        }
    }

    /**
     * Dumps the cache for all the pages at or after the given position and fetches a new page
     */
    suspend fun refreshPagesAfter(position: Int) {
        val pageNumber = items.pageOf(position)
        cachedPages.asMap().apply {
            keys.forEach { pageKey ->
                if (pageKey >= pageNumber) {
                    if (DEBUG) Timber.v("refreshPagesAfter: dropping %s", pageKey)
                    remove(pageKey)
                }
            }
        }
        fetchPageBlocking(position, true)
    }
}

/**
 * Specifies how a [RequestPager] should prepare and execute API calls
 */
@Serializable
sealed interface RequestHandler<T> {
    /**
     * Prepare the given request with the specified parameters (eg which page to fetch)
     */
    fun prepare(
        request: T,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): T

    /**
     * Execute the given request
     */
    suspend fun execute(
        api: ApiClient,
        request: T,
    ): Response<BaseItemDtoQueryResult>
}

@Serializable
object GetItemsRequestHandler : RequestHandler<GetItemsRequest> {
    /** A zero limit can return the entire result set. Keep the same filter and ask for just one row and its total. */
    suspend fun countBeforeLetter(
        api: ApiClient,
        request: GetItemsRequest,
        letter: Char,
    ): Int {
        if (letter == '#') return 0
        val response =
            execute(
                api,
                request.copy(
                    nameLessThan = letter.uppercaseChar().toString(),
                    startIndex = 0,
                    limit = 1,
                    fields = null,
                    enableImages = false,
                    enableImageTypes = null,
                    enableTotalRecordCount = true,
                    enableUserData = false,
                ),
            )
        // Like the pager, use the server offset. The single sample may itself be hidden locally.
        return response.content.totalRecordCount + (KidContentGuard.removedBy(response.headers) ?: 0)
    }

    override fun prepare(
        request: GetItemsRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetItemsRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
            enableTotalRecordCount = enableTotalRecordCount,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetItemsRequest,
    ): Response<BaseItemDtoQueryResult> = api.itemsApi.getItems(request)
}

@Serializable
object GetEpisodesRequestHandler : RequestHandler<GetEpisodesRequest> {
    override fun prepare(
        request: GetEpisodesRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetEpisodesRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetEpisodesRequest,
    ): Response<BaseItemDtoQueryResult> = api.tvShowsApi.getEpisodes(request)
}

@Serializable
object GetResumeItemsRequestHandler : RequestHandler<GetResumeItemsRequest> {
    override fun prepare(
        request: GetResumeItemsRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetResumeItemsRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
            enableTotalRecordCount = enableTotalRecordCount,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetResumeItemsRequest,
    ): Response<BaseItemDtoQueryResult> = api.itemsApi.getResumeItems(request)
}

@Serializable
object GetNextUpRequestHandler : RequestHandler<GetNextUpRequest> {
    override fun prepare(
        request: GetNextUpRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetNextUpRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
            enableTotalRecordCount = enableTotalRecordCount,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetNextUpRequest,
    ): Response<BaseItemDtoQueryResult> = api.tvShowsApi.getNextUp(request)
}

@Serializable
object GetSuggestionsRequestHandler : RequestHandler<GetSuggestionsRequest> {
    override fun prepare(
        request: GetSuggestionsRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetSuggestionsRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
            enableTotalRecordCount = enableTotalRecordCount,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetSuggestionsRequest,
    ): Response<BaseItemDtoQueryResult> = api.suggestionsApi.getSuggestions(request)
}

@Serializable
object GetPlaylistItemsRequestHandler : RequestHandler<GetPlaylistItemsRequest> {
    override fun prepare(
        request: GetPlaylistItemsRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetPlaylistItemsRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetPlaylistItemsRequest,
    ): Response<BaseItemDtoQueryResult> = api.playlistsApi.getPlaylistItems(request)
}

@Serializable
object GetGenresRequestHandler : RequestHandler<GetGenresRequest> {
    override fun prepare(
        request: GetGenresRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetGenresRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
            enableTotalRecordCount = enableTotalRecordCount,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetGenresRequest,
    ): Response<BaseItemDtoQueryResult> = api.genresApi.getGenres(request)
}

@Serializable
object GetPersonsHandler : RequestHandler<GetPersonsRequest> {
    override fun prepare(
        request: GetPersonsRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetPersonsRequest =
        request.copy(
//                startIndex = startIndex,
            limit = limit,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetPersonsRequest,
    ): Response<BaseItemDtoQueryResult> = api.personsApi.getPersons((request))
}

@Serializable
object GetStudiosRequestHandler : RequestHandler<GetStudiosRequest> {
    override fun prepare(
        request: GetStudiosRequest,
        startIndex: Int,
        limit: Int,
        enableTotalRecordCount: Boolean,
    ): GetStudiosRequest =
        request.copy(
            startIndex = startIndex,
            limit = limit,
            enableTotalRecordCount = enableTotalRecordCount,
        )

    override suspend fun execute(
        api: ApiClient,
        request: GetStudiosRequest,
    ): Response<BaseItemDtoQueryResult> = api.studiosApi.getStudios(request)
}

val requestSerializersModule =
    SerializersModule {
        polymorphic(Any::class) {
            subclass(GetItemsRequest::class)
            subclass(GetEpisodesRequest::class)
            subclass(GetResumeItemsRequest::class)
            subclass(GetNextUpRequest::class)
            subclass(GetSuggestionsRequest::class)
            subclass(GetPlaylistItemsRequest::class)
            subclass(GetGenresRequest::class)
            subclass(GetPersonsRequest::class)
            subclass(GetStudiosRequest::class)
        }
    }
