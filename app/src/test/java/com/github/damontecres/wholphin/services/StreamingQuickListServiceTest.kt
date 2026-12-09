package com.github.damontecres.wholphin.services

import android.content.Context
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.kids.KidContentGuard
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.Response
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.operations.ItemsApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemDtoQueryResult
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * A streaming collection's list follows the server's members (owner, 2026-12-07: Fox Nation said "166 items" over the
 * 32 it had that morning until the app was closed).
 */
class StreamingQuickListServiceTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val userId = UUID.randomUUID()
    private val collectionId = UUID.randomUUID()
    private val api = mockk<ApiClient>(relaxed = true)
    private val itemsApi = mockk<ItemsApi>()
    private val guard = mockk<KidContentGuard>()

    /** The collection's members on the server */
    @Volatile
    private var members: List<BaseItemDto> = titles(32)

    /** The kid session the requests are made in, or null for an adult */
    @Volatile
    private var kid: KidContentGuard.Session? = null

    /** How many of [members] the kid content rules remove from a kid session's answers */
    @Volatile
    private var hiddenFromKid = 0

    /** Requests for all the members (snapshots) */
    private val fetches = AtomicInteger()

    /** Requests for the member count only */
    private val counts = AtomicInteger()

    @Before
    fun setUp() {
        every { api.itemsApi } returns itemsApi
        coEvery { guard.sessionOf(any<ApiClient>()) } answers { kid }
        every { guard.sessionOf(any<Map<String, List<String>>>()) } answers { kid }
        every { guard.epoch() } answers { kid?.epoch ?: 0L }
        coEvery { guard.visibleIds(any(), any(), any()) } answers { secondArg<Collection<UUID>>().toSet() }
        coEvery { itemsApi.getItems(any<GetItemsRequest>()) } answers {
            val request = firstArg<GetItemsRequest>()
            assertEquals(collectionId, request.parentId)
            assertEquals(userId, request.userId)
            val counting = request.limit == 0
            if (counting) counts.incrementAndGet() else fetches.incrementAndGet()
            // The server's parental limits are in [members]; the kid content rules filter the answer in the app
            val hidden = if (kid != null && !counting) hiddenFromKid else 0
            val headers =
                if (kid != null) {
                    mapOf(
                        KidContentGuard.HEADER_FILTERED to listOf("1"),
                        KidContentGuard.HEADER_REMOVED to listOf(hidden.toString()),
                    )
                } else {
                    emptyMap()
                }
            Response(
                content =
                    BaseItemDtoQueryResult(
                        items = if (counting) emptyList() else members.drop(hidden),
                        totalRecordCount = members.size,
                        startIndex = 0,
                    ),
                status = 200,
                headers = headers,
            )
        }
    }

    private fun service() =
        StreamingQuickListService(
            mockk<Context> { every { cacheDir } returns tmp.root },
            api,
            mockk(),
            mockk(),
            guard,
        )

    /** Opens the collection's page as [CollectionViewModel] does and returns its NEW list */
    private suspend fun open(service: StreamingQuickListService): List<UUID> {
        service.opening(userId, collectionId)
        return newest(service)
    }

    /** The page's NEW list once complete, and its load finished (as a page opened later would find it) */
    private suspend fun newest(service: StreamingQuickListService): List<UUID> =
        withTimeout(5_000) {
            service
                .newest(userId, collectionId)
                .last()
                .items
                .map { it.id }
                .also { service.awaitLoaded(userId, collectionId) }
        }

    @Test
    fun `Members added on the server show the next time the page opens, without restarting`() =
        runBlocking {
            val service = service()
            assertEquals(32, open(service).size)
            members = members + titles(134)
            val reopened = open(service)
            assertEquals(166, reopened.size)
            assertEquals(members.map { it.id }.toSet(), reopened.toSet())
            assertEquals(2, fetches.get())
        }

    @Test
    fun `Members removed on the server are gone the next time the page opens`() =
        runBlocking {
            val service = service()
            open(service)
            val removed = members.first()
            members = members.drop(1)
            val reopened = open(service)
            assertEquals(31, reopened.size)
            assertTrue(removed.id !in reopened)
        }

    @Test
    fun `An unchanged collection opens from its snapshot after only a member count`() =
        runBlocking {
            val service = service()
            open(service)
            open(service)
            open(service)
            assertEquals(1, fetches.get())
            assertEquals(2, counts.get())
        }

    @Test
    fun `A saved snapshot with another count isn't shown after a restart`() =
        runBlocking {
            open(service())
            members = members + titles(134)
            assertEquals(166, open(service()).size)
            assertEquals(2, fetches.get())
        }

    @Test
    fun `An old snapshot in memory is replaced by its background refresh`() =
        runBlocking {
            open(service())
            // Saved 31 minutes ago, and since then one title left and another came: the count is the same
            val file = File(tmp.root, "streaming-collections/${userId}_$collectionId.json")
            val old = System.currentTimeMillis() - 31 * 60_000L
            file.writeText(file.readText().replace(Regex("\"savedAt\":\\d+"), "\"savedAt\":$old"))
            val gone = members.first()
            val came = titles(1).single()
            members = members.drop(1) + came
            val service = service()
            // Shown as it was saved (the count matches), refreshed in the background
            assertTrue(gone.id in open(service))
            // The page's next list shows the refresh, without the page being opened again
            withTimeout(5_000) {
                while (came.id !in newest(service)) delay(50)
            }
            assertTrue(gone.id !in newest(service))
        }

    @Test
    fun `A kid session compares the server's count with its snapshot before the rules removed any`() =
        runBlocking {
            assumeTrue(BuildConfig.KID_PROFILES_ENABLED)
            kid = KidContentGuard.Session("kid", userId, "rules", 7)
            hiddenFromKid = 2
            val service = service()
            assertEquals(30, open(service).size)
            assertEquals(30, open(service).size)
            assertEquals(1, fetches.get())
            members = members + titles(1)
            assertEquals(31, open(service).size)
            assertEquals(2, fetches.get())
        }

    @Test
    fun `An adult's snapshot never reaches a kid session`() =
        runBlocking {
            assumeTrue(BuildConfig.KID_PROFILES_ENABLED)
            val service = service()
            val adults = open(service)
            // The same member count for the kid, but other titles: the server's parental limits
            kid = KidContentGuard.Session("kid", userId, "rules", 7)
            members = titles(32)
            val kids = open(service)
            assertEquals(members.map { it.id }, kids)
            assertTrue(kids.none { it in adults })
            assertEquals(2, fetches.get())
        }

    private fun titles(count: Int) = List(count) { BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.MOVIE) }
}
