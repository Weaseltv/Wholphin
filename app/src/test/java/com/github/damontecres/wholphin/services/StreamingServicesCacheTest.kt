package com.github.damontecres.wholphin.services

import android.content.Context
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.CurrentUser
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinServer
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.ui.successQueryResult
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.api.UserPolicy
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID
import kotlin.time.Duration.Companion.hours

class StreamingServicesCacheTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val api = mockk<ApiClient>()
    private val server = JellyfinServer(UUID.randomUUID(), "WeaselPlex", "https://media.example", "10.11.0")
    private val user = JellyfinUser(1, UUID.randomUUID(), "Viewer", server.id, "fixture", policyState = PolicyState.ADULT)
    private val requests = mutableListOf<GetItemsRequest>()
    private var services = listOf(service("Netflix"), service("Hulu"))

    private fun service(
        name: String,
        count: Int = 3,
    ) = BaseItemDto(
        id = UUID.nameUUIDFromBytes(name.toByteArray()),
        type = BaseItemKind.BOX_SET,
        name = name,
        tags = listOf(StreamingCollections.TAG),
        childCount = count,
    )

    @Before
    fun setUp() {
        assumeTrue(BuildConfig.FLAVOR == "weaselfin")
        mockkObject(GetItemsRequestHandler)
        coEvery { GetItemsRequestHandler.execute(api, any()) } answers {
            val request = secondArg<GetItemsRequest>()
            requests.add(request)
            val ids = request.ids?.toSet()
            successQueryResult(services.filter { ids == null || it.id in ids })
        }
    }

    @After
    fun tearDown() {
        unmockkObject(GetItemsRequestHandler)
    }

    private fun cache(): StreamingServicesCache {
        val allowed =
            mockk<UserPolicy> {
                every { isDisabled } returns false
                every { maxParentalRating } returns null
            }
        val dto =
            mockk<UserDto> {
                every { id } returns user.id
                every { policy } returns allowed
            }
        return StreamingServicesCache(
            mockk<Context> { every { cacheDir } returns tmp.root },
            mockk<KidContentGuard> { coEvery { sessionOf(any<ApiClient>()) } returns null },
            mockk<ServerRepository> {
                every { current } returns MutableStateFlow(CurrentUser(server, user))
                every { currentUserDto } returns dto
            },
        )
    }

    @Test
    fun `Counting the known services again doesn't keep a new one hidden for longer`() =
        runBlocking {
            var now = 1_000L
            val cache = cache().apply { clock = { now } }
            assertEquals(listOf("Netflix", "Hulu"), cache.get(api, user.id, forHome = true).map { it.name })

            services = listOf(service("New"), service("Netflix"), service("Hulu", count = 0))
            now += 11.hours.inWholeMilliseconds
            assertEquals(listOf("Netflix"), cache.get(api, user.id, namesOnly = true).map { it.name })
            assertEquals(2, requests.last().ids?.size)

            // The emptied service isn't asked about again
            now += 30 * 60_000L
            assertEquals(listOf("Netflix"), cache.get(api, user.id, forHome = true).map { it.name })
            assertEquals(1, requests.last().ids?.size)

            now += 1.hours.inWholeMilliseconds
            assertEquals(listOf("New", "Netflix"), cache.get(api, user.id, forHome = true).map { it.name })
        }
}
