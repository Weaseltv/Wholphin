package com.github.damontecres.wholphin.services

import android.content.ComponentCallbacks
import android.content.ComponentCallbacks2
import android.content.Context
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.util.DeviceMemory
import com.github.damontecres.wholphin.util.WholphinDispatchers
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.operations.ItemsApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.api.UserPolicy
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class SearchIndexServiceTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()
    private val oldIO = WholphinDispatchers.IO
    private val adult =
        JellyfinUser(
            id = UUID.randomUUID(),
            name = null,
            serverId = UUID.randomUUID(),
            accessToken = "fixture",
            policyState = PolicyState.ADULT,
        )
    private val epoch = MutableStateFlow(1L)
    private val profile = SearchProfile(epoch.value, adult.serverId, adult.id)
    private val policy =
        mockk<UserPolicy> {
            every { isDisabled } returns false
            every { maxParentalRating } returns null
            every { enableAllFolders } returns true
        }
    private val dto =
        mockk<UserDto> {
            every { id } returns adult.id
            every { this@mockk.policy } returns this@SearchIndexServiceTest.policy
        }
    private val repository =
        mockk<ServerRepository> {
            every { sessionEpoch } returns epoch
            every { currentUser } returns adult
            every { currentUserDto } returns dto
        }
    private val items = mockk<ItemsApi>()
    private val api = mockk<ApiClient>(relaxed = true).also { every { it.itemsApi } returns items }
    private val guard = mockk<KidContentGuard> { coEvery { sessionOf(api) } returns null }
    private val context = mockk<Context>()
    private val movies = setOf(BaseItemKind.MOVIE)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        WholphinDispatchers.IO = dispatcher
        every { context.cacheDir } returns folder.root
    }

    @After
    fun tearDown() {
        WholphinDispatchers.IO = oldIO
        Dispatchers.resetMain()
    }

    private fun TestScope.service(memory: DeviceMemory = DeviceMemory.ROOMY) =
        SearchIndexService(context, api, guard, repository, backgroundScope).also { it.deviceMemory = { memory } }

    private fun save(
        name: String,
        time: Long = System.currentTimeMillis(),
        user: JellyfinUser = adult,
    ) {
        val type = Json.encodeToString(BaseItemKind.MOVIE)
        val id = UUID.randomUUID().toString().replace("-", "")
        val file = File(folder.root, "search-index/${user.serverId}_${user.id}.json")
        file.parentFile!!.mkdirs()
        file.writeText("""{"savedAt":$time,"types":[$type],"titles":[{"id":"$id","name":"$name","type":$type}]}""")
    }

    @Test
    fun `a profile change during save preserves the last complete Search index`() =
        runTest(dispatcher) {
            save("Original", time = 1L)
            val directory = File(folder.root, "search-index")
            val original = directory.listFiles()!!.single().readText()
            var reads = 0
            every { context.cacheDir } answers {
                // First lookup loads the old index. The second starts writing its replacement.
                if (++reads == 2) epoch.value++
                folder.root
            }
            coEvery { items.getItems(any<GetItemsRequest>()) } returns mockQueryResult()
            val service = service()
            service.warm(adult.serverId, adult.id, movies)
            runCurrent()
            assertEquals(2, reads)
            assertEquals(original, directory.listFiles()!!.single().readText())
            assertNull(service.index.value)
        }

    @Test
    fun `only abandoned partial writes are removed on index refresh`() =
        runTest(dispatcher) {
            save("Original", time = 1L)
            val directory = File(folder.root, "search-index")

            fun partial(
                name: String,
                modified: Long,
            ) = File(directory, name).apply {
                writeText("partial")
                check(setLastModified(modified))
            }
            val abandoned = partial("titles-abandoned.tmp", 1L)
            val current = partial("titles-current.tmp", System.currentTimeMillis())
            val unrelated = partial("index.tmp", 1L)
            val complete = partial("titles-other.json", 1L)
            coEvery { items.getItems(any<GetItemsRequest>()) } returns mockQueryResult()
            service().warm(adult.serverId, adult.id, movies)
            runCurrent()
            assertEquals(false, abandoned.exists())
            listOf(current, unrelated, complete).forEach { assertEquals("partial", it.readText()) }
        }

    @Test
    fun `a completed refresh replaces the old Search file and a new reader reuses it`() =
        runTest(dispatcher) {
            save("Original", time = 1L)
            coEvery { items.getItems(any<GetItemsRequest>()) } returns mockQueryResult()
            service().warm(adult.serverId, adult.id, movies)
            runCurrent()
            assertEquals("json", File(folder.root, "search-index").listFiles()!!.single().extension)
            val reader = service()
            reader.warm(adult.serverId, adult.id, movies)
            runCurrent()
            assertEquals(
                0,
                reader.index.value
                    ?.entries
                    ?.size,
            )
            coVerify(exactly = 1) { items.getItems(any<GetItemsRequest>()) }
        }

    @Test
    fun `Home prepares one private copy and Search alone refreshes old titles`() =
        runTest(dispatcher) {
            val service = service()
            save("Old", time = 1L)
            repeat(2) { service.prepare(profile, policy) }
            runCurrent()
            verify(exactly = 1) { context.cacheDir }
            coVerify(exactly = 0) { items.getItems(any<GetItemsRequest>()) }
            assertNull(service.index.value)
            coEvery { items.getItems(any<GetItemsRequest>()) } returns mockQueryResult()
            service.warm(adult.serverId, adult.id, movies)
            runCurrent()
            coVerify(exactly = 1) { items.getItems(any<GetItemsRequest>()) }
            assertEquals(
                0,
                service.index.value
                    ?.entries
                    ?.size,
            )
            save("Late")
            service.prepare(profile, policy)
            runCurrent()
            assertEquals(
                0,
                service.index.value
                    ?.entries
                    ?.size,
            )
        }

    @Test
    fun `small boxes read the index only when Search opens`() =
        runTest(dispatcher) {
            save("Heat")
            for (memory in listOf(DeviceMemory.LOW, DeviceMemory.COMPACT)) {
                clearMocks(context, answers = false)
                val service = service(memory)
                service.prepare(profile, policy)
                runCurrent()
                verify(exactly = 0) { context.cacheDir }
                service.warm(adult.serverId, adult.id, movies)
                runCurrent()
                assertEquals(
                    "Heat",
                    service.index.value
                        ?.entries
                        ?.single()
                        ?.name,
                )
            }
        }

    @Test
    fun `memory pressure releases the prepared copy and Search reads it again`() =
        runTest(dispatcher) {
            val callbacks = slot<ComponentCallbacks>()
            every { context.registerComponentCallbacks(capture(callbacks)) } just runs
            save("Heat")
            val service = service()
            val system = callbacks.captured as ComponentCallbacks2

            fun reads(count: Int) = verify(exactly = count) { context.cacheDir }
            service.prepare(profile, policy)
            runCurrent()
            // Only out of sight: kept, so Home has nothing to prepare again
            system.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            runCurrent()
            service.prepare(profile, policy)
            runCurrent()
            reads(1)

            system.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
            runCurrent()
            service.warm(adult.serverId, adult.id, movies)
            runCurrent()
            reads(2)
            assertEquals(
                "Heat",
                service.index.value
                    ?.entries
                    ?.single()
                    ?.name,
            )
            // Search's own copy stays
            system.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
            runCurrent()
            assertEquals(
                1,
                service.index.value
                    ?.entries
                    ?.size,
            )
        }

    @Test
    fun `Search and Home arriving together decode a fresh index once`() =
        runTest(dispatcher) {
            val service = service()
            save("Heat")
            service.warm(adult.serverId, adult.id, movies)
            service.prepare(profile, policy)
            runCurrent()
            assertEquals(
                "Heat",
                service.index.value
                    ?.entries
                    ?.single()
                    ?.name,
            )
            verify(exactly = 1) { context.cacheDir }
            coVerify(exactly = 0) { items.getItems(any<GetItemsRequest>()) }
        }

    @Test
    fun `A switch during the shared read discards it even when the original member returns`() =
        runTest(dispatcher) {
            val service = service()
            save("Old")
            every { context.cacheDir } answers {
                epoch.value += 2
                folder.root
            }
            service.warm(adult.serverId, adult.id, movies)
            service.prepare(profile, policy)
            runCurrent()
            assertNull(service.index.value)
            every { context.cacheDir } returns folder.root
            save("New")
            service.warm(adult.serverId, adult.id, movies)
            runCurrent()
            assertEquals(
                "New",
                service.index.value
                    ?.entries
                    ?.single()
                    ?.name,
            )
            coVerify(exactly = 0) { items.getItems(any<GetItemsRequest>()) }
        }

    @Test
    fun `New profile Search skips and cancels an earlier queued read`() =
        runTest(dispatcher) {
            val service = service()
            val next = adult.copy(id = UUID.randomUUID())
            save("New", user = next)
            // Switch and open Search before the optional IO worker gets a turn.
            service.prepare(profile, policy)
            epoch.value++
            every { repository.currentUser } returns next
            service.warm(next.serverId, next.id, movies)
            runCurrent()
            assertEquals(next.id, service.index.value?.userId)
            assertEquals(
                "New",
                service.index.value
                    ?.entries
                    ?.single()
                    ?.name,
            )
            verify(exactly = 1) { context.cacheDir }
            coVerify(exactly = 0) { items.getItems(any<GetItemsRequest>()) }
        }

    @Test
    fun `Changing the session releases the index even before Search opens again`() =
        runTest(dispatcher) {
            val service = service()
            save("Old")
            service.prepare(profile, policy)
            runCurrent()
            epoch.value++
            runCurrent()
            save("New")
            service.prepare(profile.copy(epoch = epoch.value), policy)
            runCurrent()
            assertNull(service.index.value)
            service.warm(adult.serverId, adult.id, movies)
            runCurrent()
            assertEquals(
                "New",
                service.index.value
                    ?.entries
                    ?.single()
                    ?.name,
            )
            verify(exactly = 2) { context.cacheDir }
            epoch.value++
            runCurrent()
            assertNull(service.index.value)
            coVerify(exactly = 0) { items.getItems(any<GetItemsRequest>()) }
        }

    @Test
    fun `No speculative reads for kids or unknown disabled restricted or unverified profiles`() =
        runTest(dispatcher) {
            val service = service()
            service.prepare(profile.copy(epoch = 0), policy)
            service.prepare(profile.copy(serverId = UUID.randomUUID()), policy)
            val ineligible =
                listOf(
                    adult.copy(policyState = PolicyState.KID),
                    adult.copy(policyState = PolicyState.UNKNOWN),
                    adult.copy(accessToken = null),
                )
            for (user in ineligible) {
                every { repository.currentUser } returns user
                service.prepare(profile, policy)
                runCurrent()
            }
            every { repository.currentUser } returns adult
            every { repository.currentUserDto } returns null
            service.prepare(profile, policy)
            runCurrent()
            every { repository.currentUserDto } returns dto
            every { policy.isDisabled } returns true
            service.prepare(profile, policy)
            runCurrent()
            every { policy.isDisabled } returns false
            every { policy.maxParentalRating } returns 5
            service.prepare(profile, policy)
            runCurrent()
            every { policy.maxParentalRating } returns null
            every { policy.enableAllFolders } returns false
            every { policy.enabledFolders } returns emptyList()
            service.prepare(profile, policy)
            runCurrent()
            verify(exactly = 0) { context.cacheDir }
            coVerify(exactly = 0) { items.getItems(any<GetItemsRequest>()) }
        }
}
