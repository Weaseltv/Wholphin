package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinUser
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.Response
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.operations.ItemsApi
import org.jellyfin.sdk.model.api.BaseItemDtoQueryResult
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class SearchLookupServiceTest {
    private val user = JellyfinUser(id = UUID.randomUUID(), serverId = UUID.randomUUID(), name = null, accessToken = null)
    private val epoch = MutableStateFlow(1L)
    private val repository =
        mockk<ServerRepository> {
            every { currentUser } returns user
            every { sessionEpoch } returns epoch
        }
    private val items = mockk<ItemsApi>()
    private val api = mockk<ApiClient>(relaxed = true).also { every { it.itemsApi } returns items }
    private val query = GetItemsRequest(userId = user.id, searchTerm = "example")
    private val profile = repository.searchProfile()!!
    private val empty =
        Response(
            content = BaseItemDtoQueryResult(items = emptyList(), totalRecordCount = 0, startIndex = 0),
            status = 200,
            headers = emptyMap(),
        )

    @Test
    fun `identical requests join and only the last cancellation stops the call`() =
        runTest {
            val lookups = SearchLookupService(this, api, repository)
            var starts = 0
            var cancellations = 0
            coEvery { items.getItems(any<GetItemsRequest>()) } coAnswers {
                starts++
                try {
                    awaitCancellation()
                } finally {
                    cancellations++
                }
            }
            val first = launch { lookups.items(profile, query) }
            val second = launch { lookups.items(profile, query.copy()) }
            runCurrent()
            assertEquals(1, starts)
            first.cancelAndJoin()
            runCurrent()
            assertEquals(0, cancellations)
            second.cancelAndJoin()
            runCurrent()
            assertEquals(1, cancellations)
        }

    @Test
    fun `distinct terms are bounded and leave room for ranked IDs`() =
        runTest {
            val lookups = SearchLookupService(this, api, repository)
            val release = CompletableDeferred<Unit>()
            var terms = 0
            var ids = 0
            coEvery { items.getItems(any<GetItemsRequest>()) } coAnswers {
                if (firstArg<GetItemsRequest>().ids.isNullOrEmpty()) terms++ else ids++
                release.await()
                empty
            }
            repeat(8) { index -> launch { lookups.items(profile, query.copy(searchTerm = "term$index")) } }
            repeat(3) { launch { lookups.items(profile, GetItemsRequest(userId = user.id, ids = listOf(UUID.randomUUID()))) } }
            runCurrent()
            assertEquals(3, terms)
            assertEquals(1, ids)
            release.complete(Unit)
            runCurrent()
            assertEquals(8, terms)
            assertEquals(3, ids)
        }

    @Test
    fun `a ceiling change isolates even the same user and completed responses are never reused`() =
        runTest {
            val lookups = SearchLookupService(this, api, repository)
            val release = CompletableDeferred<Unit>()
            var calls = 0
            coEvery { items.getItems(any<GetItemsRequest>()) } coAnswers {
                if (++calls == 1) release.await()
                empty
            }
            val stale = async { lookups.items(profile, query) }
            runCurrent()
            epoch.value++
            val newProfile = repository.searchProfile()!!
            lookups.items(newProfile, query)
            lookups.items(newProfile, query)
            release.complete(Unit)
            runCurrent()
            assertTrue(stale.isCancelled)
            assertEquals(3, calls)
        }
}
