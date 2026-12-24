package com.github.damontecres.wholphin.services

import android.content.ComponentCallbacks
import android.content.ComponentCallbacks2
import android.content.Context
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.GetItemsFilter
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.kids.KidContentGuard
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.Response
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.exception.SecureConnectionException
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.operations.ItemsApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemDtoQueryResult
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.SyncPlayUserAccessType
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.jellyfin.sdk.model.api.UserPolicy
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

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

    /** Requests for the lightweight streaming header */
    private val headerFetches = AtomicInteger()

    @Volatile
    private var lastBulkRequest: GetItemsRequest? = null

    @Volatile
    private var lastHeaderRequest: GetItemsRequest? = null

    @Volatile
    private var onCount: suspend () -> Unit = {}

    @Volatile
    private var onFetch: suspend () -> Unit = {}

    @Volatile
    private var onHeader: suspend () -> Unit = {}

    @Before
    fun setUp() {
        every { api.itemsApi } returns itemsApi
        coEvery { guard.sessionOf(any<ApiClient>()) } answers { kid }
        every { guard.sessionOf(any<Map<String, List<String>>>()) } answers { kid }
        every { guard.epoch() } answers { kid?.epoch ?: 0L }
        coEvery { guard.currentPolicy() } answers { kid?.rules?.let { KidContentGuard.Policy("kid", 10) } }
        coEvery { guard.visibleIds(any(), any(), any()) } answers { secondArg<Collection<UUID>>().toSet() }
        coEvery { itemsApi.getItems(any<GetItemsRequest>()) } coAnswers {
            val request = firstArg<GetItemsRequest>()
            if (request.tags == listOf(StreamingCollections.TAG)) {
                assertEquals(userId, request.userId)
                lastHeaderRequest = request
                headerFetches.incrementAndGet()
                onHeader()
                val headerDto =
                    BaseItemDto(
                        id = collectionId,
                        name = "Netflix",
                        type = BaseItemKind.BOX_SET,
                        tags = listOf(StreamingCollections.TAG),
                    )
                return@coAnswers Response(
                    content = BaseItemDtoQueryResult(items = listOf(headerDto), totalRecordCount = 1, startIndex = 0),
                    status = 200,
                    headers = emptyMap(),
                )
            }
            assertEquals(collectionId, request.parentId)
            assertEquals(userId, request.userId)
            val counting = request.enableTotalRecordCount == true
            if (counting) {
                assertEquals(1, request.limit)
                assertEquals(false, request.enableImages)
                assertEquals(false, request.enableUserData)
                counts.incrementAndGet()
                onCount()
            } else {
                lastBulkRequest = request
                fetches.incrementAndGet()
                onFetch()
            }
            // The server's parental limits are in [members]; the kid content rules filter the answer in the app
            val page = if (counting) members.take(1) else members
            val hidden = if (kid != null) minOf(hiddenFromKid, page.size) else 0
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
                        items = page.drop(hidden),
                        totalRecordCount = members.size - hidden,
                        startIndex = 0,
                    ),
                status = 200,
                headers = headers,
            )
        }
    }

    private fun emptyRepository(): ServerRepository =
        mockk {
            every { currentUser } returns null
            every { currentUserDto } returns null
            every { sessionEpoch } returns MutableStateFlow(0L)
        }

    private fun service(
        rows: JustWatchRowService = mockk(),
        serverRepository: ServerRepository = emptyRepository(),
    ) = StreamingQuickListService(
        mockk<Context> { every { cacheDir } returns tmp.root },
        api,
        mockk(),
        rows,
        guard,
        serverRepository,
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

    private val adult = HomeSettingsOwner(userId, epoch = 7, kid = false)

    private fun repository(): ServerRepository {
        val user = JellyfinUser(1, userId, "Viewer", UUID.randomUUID(), "fixture", policyState = PolicyState.ADULT)
        val allowed =
            mockk<UserPolicy> {
                every { isDisabled } returns false
                every { maxParentalRating } returns null
                every { enableAllFolders } returns true
            }
        val dto =
            mockk<UserDto> {
                every { id } returns userId
                every { policy } returns allowed
            }
        return mockk {
            every { currentUser } returns user
            every { currentUserDto } returns dto
            every { sessionEpoch } returns MutableStateFlow(adult.epoch)
        }
    }

    private val policy =
        UserPolicy(
            isAdministrator = false,
            isHidden = false,
            isDisabled = false,
            maxParentalRating = null,
            enableUserPreferenceAccess = true,
            enableRemoteControlOfOtherUsers = false,
            enableSharedDeviceControl = false,
            enableRemoteAccess = true,
            enableLiveTvManagement = false,
            enableLiveTvAccess = false,
            enableMediaPlayback = true,
            enableAudioPlaybackTranscoding = true,
            enableVideoPlaybackTranscoding = true,
            enablePlaybackRemuxing = true,
            forceRemoteSourceTranscoding = false,
            enableContentDeletion = false,
            enableContentDownloading = false,
            enableSyncTranscoding = false,
            enableMediaConversion = false,
            enableAllDevices = true,
            enableAllChannels = true,
            enableAllFolders = true,
            invalidLoginAttemptCount = 0,
            loginAttemptsBeforeLockout = 3,
            maxActiveSessions = 0,
            enablePublicSharing = false,
            remoteClientBitrateLimit = 0,
            authenticationProviderId = "default",
            passwordResetProviderId = "default",
            syncPlayAccess = SyncPlayUserAccessType.NONE,
        )
    private val serverId = UUID.randomUUID()

    /** The verified adult, signed in on [server] under [access] */
    private fun signedIn(
        server: UUID = serverId,
        access: UserPolicy = policy,
    ): ServerRepository {
        val user = JellyfinUser(1, userId, "Viewer", server, "fixture", policyState = PolicyState.ADULT)
        val dto =
            mockk<UserDto> {
                every { id } returns userId
                every { policy } returns access
            }
        return mockk {
            every { currentUser } returns user
            every { currentUserDto } returns dto
            every { sessionEpoch } returns MutableStateFlow(adult.epoch)
        }
    }

    /** The adult's list as an earlier start of the app saved it */
    private suspend fun saveForAdult(): File {
        kid = KidContentGuard.Session("adult", userId, null, adult.epoch)
        open(service(serverRepository = signedIn()))
        val target = File(tmp.root, "streaming-collections/${userId}_$collectionId.json")
        withTimeout(5_000) { while (!target.exists()) delay(5) }
        assertTrue("\"owner\"" in target.readText())
        fetches.set(0)
        counts.set(0)
        return target
    }

    private fun impatient(repository: ServerRepository = signedIn()) =
        service(serverRepository = repository).apply { checkWait = 50.milliseconds }

    private suspend fun seedAdultTile(): File {
        open(service())
        val target = File(tmp.root, "streaming-collections/${userId}_$collectionId.json")
        withTimeout(5_000) { while (!target.exists()) delay(5) }
        kid = KidContentGuard.Session("adult", userId, null, adult.epoch)
        fetches.set(0)
        counts.set(0)
        return target
    }

    private fun fileKey(target: File): Any =
        requireNotNull(Files.readAttributes(target.toPath(), BasicFileAttributes::class.java).fileKey())

    @Test
    fun `A session switch cancels a focused read without opening a list`() =
        runBlocking {
            seedAdultTile()
            val repository = repository()
            val epoch = MutableStateFlow(adult.epoch)
            every { repository.sessionEpoch } returns epoch
            val service = service()
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            service.focusedFileKey = { target ->
                started.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                fileKey(target)
            }
            val read = requireNotNull(service.prepareFocused(repository, adult, collectionId))
            try {
                withTimeout(5_000) { started.await() }
                epoch.value += 1
                withTimeout(2_000) { while (!read.isCancelled) delay(5) }
            } finally {
                release.countDown()
                read.join()
            }
            assertTrue(read.isCancelled)
            assertEquals(0, counts.get())
            assertEquals(0, fetches.get())
        }

    @Test
    fun `Focused preparation requires the same known adult profile and epoch`() =
        runBlocking {
            seedAdultTile()
            val repository = repository()
            val service = service()
            val user = requireNotNull(repository.currentUser)
            assertNull(service.prepareFocused(repository, adult.copy(kid = true), collectionId))
            assertNull(service.prepareFocused(repository, adult.copy(userId = UUID.randomUUID()), collectionId))
            assertNull(service.prepareFocused(repository, adult.copy(epoch = 8), collectionId))
            for (state in listOf(PolicyState.UNKNOWN, PolicyState.KID)) {
                every { repository.currentUser } returns user.copy(policyState = state)
                assertNull(service.prepareFocused(repository, adult, collectionId))
            }
            every { repository.currentUser } returns user
            kid = kid?.copy(rules = "restricted")
            val reads = AtomicInteger()
            service.focusedFileKey = {
                reads.incrementAndGet()
                fileKey(it)
            }
            requireNotNull(service.prepareFocused(repository, adult, collectionId)).join()
            assertEquals(0, reads.get())
            assertEquals(0, counts.get())
            assertEquals(0, fetches.get())
        }

    @Test
    fun `A focused tile returns immediately and only the open joins the read and validates once`() =
        runBlocking {
            seedAdultTile()
            val service = service()
            val repository = repository()
            val ready = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val stamps = AtomicInteger()
            service.focusedFileKey = { target ->
                if (stamps.incrementAndGet() == 2) {
                    ready.complete(Unit)
                    check(release.await(5, TimeUnit.SECONDS))
                }
                fileKey(target)
            }
            val counted = CompletableDeferred<Unit>()
            val confirm = CompletableDeferred<Unit>()
            onCount = {
                counted.complete(Unit)
                confirm.await()
            }
            try {
                val read = requireNotNull(service.prepareFocused(repository, adult, collectionId))
                withTimeout(5_000) { ready.await() }
                assertFalse(read.isCompleted)
                assertNull(service.prepareFocused(repository, adult, UUID.randomUUID()))
                assertEquals(0, counts.get())
                assertEquals(0, fetches.get())
                val page = async(start = CoroutineStart.UNDISPATCHED) { open(service) }
                withTimeout(5_000) { counted.await() }
                release.countDown()
                read.join()
                assertFalse(page.isCompleted)
                confirm.complete(Unit)
                assertEquals(members.map { it.id }, page.await())
                assertEquals(4, stamps.get()) // Check both sides of the decode and both sides of the count.
                assertEquals(1, counts.get())
                assertEquals(0, fetches.get())
                assertNull(service.prepareFocused(repository, adult, collectionId))
            } finally {
                release.countDown()
                confirm.complete(Unit)
            }
        }

    @Test
    fun `A completed focus read stays private and a count outage keeps the ordinary adult disk fallback`() =
        runBlocking {
            seedAdultTile()
            val repository = repository()
            val service = service()
            val stamps = AtomicInteger()
            service.focusedFileKey = {
                stamps.incrementAndGet()
                fileKey(it)
            }
            requireNotNull(service.prepareFocused(repository, adult, collectionId)).join()
            assertNull(service.prepareFocused(repository, adult, collectionId))
            assertEquals(0, counts.get())
            assertEquals(0, fetches.get())
            onCount = { throw java.io.IOException() }
            assertEquals(members.map { it.id }, open(service))
            assertEquals(4, stamps.get())
            assertEquals(1, counts.get())
            assertEquals(0, fetches.get())
        }

    @Test
    fun `A same-size atomic replacement during validation wins even with the same modification time`() =
        runBlocking {
            val target = seedAdultTile()
            val service = service()
            service.focusedFileKey = ::fileKey
            requireNotNull(service.prepareFocused(repository(), adult, collectionId)).join()
            val old = members.first().id.toString()
            val replacement = titles(1).single()
            val new = replacement.id.toString()
            val original = target.readText()
            val changed =
                original
                    .replace(old, new, ignoreCase = true)
                    .replace(old.replace("-", ""), new.replace("-", ""), ignoreCase = true)
            assertTrue(changed != original)
            val fresh = File(target.parentFile, "replacement.json")
            fresh.writeText(changed)
            assertEquals(target.length(), fresh.length())
            Files.setLastModifiedTime(fresh.toPath(), Files.getLastModifiedTime(target.toPath()))
            onCount = {
                Files.move(fresh.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                members = listOf(replacement) + members.drop(1)
            }
            assertEquals(replacement.id, open(service).first())
            assertEquals(1, counts.get())
            assertEquals(0, fetches.get())
        }

    @Test
    fun `A changed profile revokes the prepared copy and a denied check cannot publish it`() =
        runBlocking {
            seedAdultTile()
            val repository = repository()
            val service = service()
            val stamps = AtomicInteger()
            service.focusedFileKey = {
                stamps.incrementAndGet()
                fileKey(it)
            }
            requireNotNull(service.prepareFocused(repository, adult, collectionId)).join()
            val sameMember = requireNotNull(repository.currentUser).copy(rowId = 2)
            every { repository.currentUser } returns sameMember
            assertEquals(members.map { it.id }, open(service))
            assertEquals(2, stamps.get()) // Profile changed, so opening used the ordinary disk read.
            val next = this@StreamingQuickListServiceTest.service()
            next.focusedFileKey = ::fileKey
            requireNotNull(next.prepareFocused(repository, adult, collectionId)).join()
            onCount = { throw InvalidStatusException(403) }
            val failure = runCatching { open(next) }.exceptionOrNull()
            assertEquals(403, (failure as? InvalidStatusException)?.status)
            assertEquals(2, counts.get())
            assertEquals(0, fetches.get())
        }

    @Test
    fun `A changed policy discards preparation and a changed count still replaces membership once`() =
        runBlocking {
            seedAdultTile()
            val repository = repository()
            val service = service()
            val stamps = AtomicInteger()
            service.focusedFileKey = {
                stamps.incrementAndGet()
                fileKey(it)
            }
            requireNotNull(service.prepareFocused(repository, adult, collectionId)).join()
            every { repository.currentUserDto } returns null
            members = members.drop(1)
            assertEquals(members.map { it.id }, open(service))
            assertEquals(2, stamps.get())
            assertEquals(1, counts.get())
            assertEquals(1, fetches.get())
        }

    @Test
    fun `A failed background request stops the pass and does not repeat on the next Home refresh`() =
        runBlocking {
            val calls = AtomicInteger()
            val other = UUID.randomUUID()
            for (failure in listOf(InvalidStatusException(401), InvalidStatusException(403), InvalidStatusException(429))) {
                calls.set(0)
                coEvery { itemsApi.getItems(any<GetItemsRequest>()) } coAnswers {
                    calls.incrementAndGet()
                    throw failure
                }
                val service = service()
                repeat(2) {
                    withTimeout(5_000) {
                        service.schedulePrefetch(userId, listOf(collectionId, other), Duration.ZERO, Duration.ZERO).join()
                    }
                }
                assertEquals(1, calls.get())
            }
        }

    @Test
    fun `One service that fails does not keep the others from loading ahead`() =
        runBlocking {
            val asked = mutableListOf<UUID?>()
            val others = List(2) { UUID.randomUUID() }
            coEvery { itemsApi.getItems(any<GetItemsRequest>()) } coAnswers {
                val parent = firstArg<GetItemsRequest>().parentId
                asked += parent
                if (parent == others[0]) throw java.io.IOException("fixture")
                Response(
                    content = BaseItemDtoQueryResult(items = members, totalRecordCount = members.size, startIndex = 0),
                    status = 200,
                    headers = emptyMap(),
                )
            }
            val service = service()
            val services = listOf(collectionId, others[0], others[1])
            // The next Home load doesn't start over at once
            repeat(2) {
                withTimeout(5_000) { service.schedulePrefetch(userId, services, Duration.ZERO, Duration.ZERO).join() }
            }
            assertEquals(services, asked)
        }

    @Test
    fun `A tile count the list can never match is fetched for once, not on every Home load`() =
        runBlocking {
            // The tile also counts linked episodes, which the list leaves out
            suspend fun homeLoad(tileCount: Int) =
                withTimeout(5_000) {
                    service()
                        .schedulePrefetch(
                            userId,
                            listOf(collectionId),
                            Duration.ZERO,
                            Duration.ZERO,
                            mapOf(collectionId to tileCount),
                        ).join()
                    val saved = File(tmp.root, "streaming-collections/${userId}_$collectionId.json")
                    while (!saved.exists() || "\"childCount\":$tileCount" !in saved.readText()) delay(5)
                }
            homeLoad(members.size + 5)
            assertEquals(1, fetches.get())
            homeLoad(members.size + 5)
            assertEquals(1, fetches.get())
            // A change on the server moves the tile's count, and the list is fetched for it
            homeLoad(members.size + 6)
            assertEquals(2, fetches.get())
        }

    @Test
    fun `Focusing a tile again soon after its answer expired asks nothing`() =
        runBlocking {
            seedAdultTile()
            var clockNanos = 1_000_000_000L
            val service = service(serverRepository = repository()).apply { nanoTime = { clockNanos } }
            service.prevalidateFocused(collectionId)
            service.awaitPrevalidation()
            assertEquals(1, headerFetches.get())
            clockNanos += 20_000_000_000L
            service.prevalidateFocused(collectionId)
            service.awaitPrevalidation()
            assertEquals(1, headerFetches.get())
            clockNanos += 11_000_000_000L
            service.prevalidateFocused(collectionId)
            service.awaitPrevalidation()
            assertEquals(2, headerFetches.get())
        }

    @Test
    fun `When memory runs short only the list used last stays`() =
        runBlocking {
            val callbacks = slot<ComponentCallbacks>()
            val context =
                mockk<Context> {
                    every { cacheDir } returns tmp.root
                    every { registerComponentCallbacks(capture(callbacks)) } just Runs
                }
            val service = StreamingQuickListService(context, api, mockk(), mockk(), guard, emptyRepository())
            newest(service)
            val other = UUID.randomUUID()
            coEvery { itemsApi.getItems(match<GetItemsRequest> { it.parentId == other }) } returns
                Response(
                    content = BaseItemDtoQueryResult(items = members, totalRecordCount = members.size, startIndex = 0),
                    status = 200,
                    headers = emptyMap(),
                )
            withTimeout(5_000) {
                val saved = File(tmp.root, "streaming-collections/${userId}_$collectionId.json")
                while (!saved.exists()) delay(5)
                service.newest(userId, other).last()
                service.awaitLoaded(userId, other)
                assertEquals(2, service.listsInMemory())
                (callbacks.captured as ComponentCallbacks2).onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
                while (service.listsInMemory() != 1) delay(5)
            }
            // The list dropped comes back from disk
            assertEquals(members.map { it.id }, newest(service))
            assertEquals(1, fetches.get())
        }

    @Test
    fun `A switch before background loading stops the old pass even for the same account`() =
        runBlocking {
            val service = service()
            val start = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            coEvery { guard.sessionOf(any<ApiClient>()) } coAnswers {
                val before = kid
                start.complete(Unit)
                resume.await()
                before
            }
            val job = service.schedulePrefetch(userId, listOf(collectionId), Duration.ZERO, Duration.ZERO)
            try {
                withTimeout(5_000) { start.await() }
                kid = KidContentGuard.Session("other", userId, "restricted", 9)
                resume.complete(Unit)
                withTimeout(5_000) { job.join() }
                assertEquals(0, fetches.get())
                assertEquals(0, counts.get())
            } finally {
                resume.complete(Unit)
            }
        }

    @Test
    fun `Home prefetch skips titles the foreground visit just loaded`() =
        runBlocking {
            val service = service()
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            onFetch = {
                started.complete(Unit)
                resume.await()
            }
            val visit = async { newest(service) }
            try {
                withTimeout(5_000) { started.await() }
                val job = service.schedulePrefetch(userId, listOf(collectionId), Duration.ZERO, Duration.ZERO)
                resume.complete(Unit)
                assertEquals(members.map { it.id }, visit.await())
                withTimeout(5_000) { job.join() }
                assertEquals(1, fetches.get())
                assertEquals(0, counts.get())
            } finally {
                resume.complete(Unit)
            }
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
    fun `A new member in the count reply invalidates an equal size list before first publication`() =
        runBlocking {
            val service = service()
            val previous = open(service)
            val replacement = titles(1).single()
            members = listOf(replacement) + members.drop(1)
            service.opening(userId, collectionId)
            val first = withTimeout(5_000) { service.newest(userId, collectionId).first { it.items.isNotEmpty() } }
            assertEquals(members.map { it.id }, first.items.map { it.id })
            assertFalse(first.items.any { it.id == previous.first() })
            assertEquals(1, counts.get())
            assertEquals(2, fetches.get())
        }

    @Test
    fun `An unsorted probe can return a known title from any position without a bulk request`() =
        runBlocking {
            val service = service()
            val ordered = open(service)
            members = members.reversed()
            assertEquals(ordered, open(service))
            assertEquals(1, counts.get())
            assertEquals(1, fetches.get())
        }

    @Test
    fun `An old snapshot in memory is replaced by its background refresh`() =
        runBlocking {
            open(service())
            // Saved 31 minutes ago, and since then one title left and another came: the count is the same
            val file = File(tmp.root, "streaming-collections/${userId}_$collectionId.json")
            val old = System.currentTimeMillis() - 31 * 60_000L
            withTimeout(5_000) { while (!file.exists()) delay(5) }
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

    @Test
    fun `Overlapping page opens share a single membership request`() =
        runBlocking {
            val service = service()
            open(service)
            val start = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            onCount = {
                start.complete(Unit)
                resume.await()
            }
            val first = service.opening(userId, collectionId)
            withTimeout(5_000) { start.await() }
            service.opening(userId, collectionId)
            first.close()
            resume.complete(Unit)
            assertEquals(32, newest(service).size)
            assertEquals(1, counts.get())
            assertEquals(1, fetches.get())
        }

    @Test
    fun `Closing an unclaimed open cancels its count`() =
        runBlocking {
            val service = service()
            open(service)
            val start = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            onCount = {
                start.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }
            val pending = service.opening(userId, collectionId)
            withTimeout(5_000) { start.await() }
            pending.close()
            withTimeout(5_000) { stopped.await() }
            assertEquals(1, counts.get())
        }

    @Test
    fun `Changing filters while the first bulk fetch runs keeps that single request`() =
        runBlocking {
            val service = service()
            val start = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            onFetch = {
                start.complete(Unit)
                resume.await()
            }
            val old = async(start = CoroutineStart.UNDISPATCHED) { open(service) }
            withTimeout(5_000) { start.await() }
            old.cancelAndJoin()
            val replacement =
                async(start = CoroutineStart.UNDISPATCHED) {
                    service.newest(userId, collectionId, listOf(BaseItemKind.MOVIE)).last()
                }
            resume.complete(Unit)
            assertEquals(32, withTimeout(5_000) { replacement.await().items.size })
            assertEquals(1, fetches.get())
            assertEquals(0, counts.get())
        }

    @Test
    fun `A server outage never repeats an adult count`() =
        runBlocking {
            val service = service()
            val before = open(service)
            onCount = { throw InvalidStatusException(503) }
            assertEquals(before, open(service))
            assertEquals(1, counts.get())
            assertEquals(1, fetches.get())
        }

    @Test
    fun `Reopening joins a claimed count after handoff and shares the replacement with a second consumer`() =
        runBlocking {
            val service = service()
            open(service)
            members = members + titles(1)
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            onCount = {
                started.complete(Unit)
                resume.await()
            }
            try {
                val pending = service.opening(userId, collectionId)
                withTimeout(5_000) { started.await() }
                // first() claims the speculative check and then leaves before a complete list arrives.
                assertFalse(service.newest(userId, collectionId).first().complete)
                pending.close()
                delay(600)
                service.opening(userId, collectionId)
                val first = async(start = CoroutineStart.UNDISPATCHED) { newest(service) }
                val joined = CompletableDeferred<Unit>()
                val second =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        service
                            .newest(userId, collectionId, listOf(BaseItemKind.MOVIE))
                            .onEach { if (!it.complete) joined.complete(Unit) }
                            .last()
                    }
                withTimeout(5_000) { joined.await() }
                first.cancelAndJoin()
                resume.complete(Unit)
                assertEquals(members.map { it.id }, withTimeout(5_000) { second.await().items.map { it.id } })
                assertEquals(1, counts.get())
                assertEquals(2, fetches.get())
            } finally {
                resume.complete(Unit)
            }
        }

    @Test
    fun `A mismatched count after Back finishes without starting a replacement`() =
        runBlocking {
            val service = service()
            open(service)
            members = members.drop(1)
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val answered = CompletableDeferred<Unit>()
            onCount = {
                started.complete(Unit)
                resume.await()
                answered.complete(Unit)
            }
            try {
                service.opening(userId, collectionId)
                withTimeout(5_000) { started.await() }
                assertFalse(service.newest(userId, collectionId).first().complete)
                delay(600)
                resume.complete(Unit)
                withTimeout(5_000) {
                    answered.await()
                    service.awaitLoaded(userId, collectionId)
                }
                assertEquals(1, counts.get())
                assertEquals(1, fetches.get())
            } finally {
                resume.complete(Unit)
            }
        }

    @Test
    fun `A matching count after Back does not start an old snapshot refresh`() =
        runBlocking {
            open(service())
            val file = File(tmp.root, "streaming-collections/${userId}_$collectionId.json")
            val old = System.currentTimeMillis() - 31 * 60_000L
            withTimeout(5_000) { while (!file.exists()) delay(5) }
            val text = file.readText()
            val aged = text.replace(Regex("\"savedAt\":\\d+"), "\"savedAt\":$old")
            assertTrue(text != aged)
            file.writeText(aged)
            val service = service()
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            onCount = {
                started.complete(Unit)
                resume.await()
            }
            try {
                service.opening(userId, collectionId)
                withTimeout(5_000) { started.await() }
                assertFalse(service.newest(userId, collectionId).first().complete)
                delay(600)
                resume.complete(Unit)
                withTimeout(5_000) { service.awaitLoaded(userId, collectionId) }
                // Give a mistakenly scheduled background job time to reach the fake server.
                delay(450)
                assertEquals(1, counts.get())
                assertEquals(1, fetches.get())
            } finally {
                resume.complete(Unit)
            }
        }

    @Test
    fun `A new collector can claim a pending bulk during session resolution`() =
        runBlocking {
            val reads = AtomicInteger()
            val pending = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            coEvery { guard.sessionOf(any<ApiClient>()) } coAnswers {
                // key() and fetchMembers() both check the session. Pause just before sending.
                if (reads.incrementAndGet() == 2) {
                    pending.complete(Unit)
                    resume.await()
                }
                kid
            }
            val service = service()
            val initial = async { newest(service) }
            try {
                withTimeout(5_000) { pending.await() }
                initial.cancelAndJoin()
                resume.complete(Unit)
                assertEquals(members.map { it.id }, newest(service))
                assertEquals(1, fetches.get())
            } finally {
                resume.complete(Unit)
            }
        }

    @Test
    fun `An in-flight direct count is shared after Back and a denial still fails closed`() =
        runBlocking {
            open(service())
            val file = File(tmp.root, "streaming-collections/${userId}_$collectionId.json")
            withTimeout(5_000) { while (!file.exists()) delay(5) }
            val service = service()
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            onCount = {
                started.complete(Unit)
                resume.await()
                throw InvalidStatusException(403)
            }
            val original = async(start = CoroutineStart.UNDISPATCHED) { newest(service) }
            try {
                withTimeout(5_000) { started.await() }
                original.cancelAndJoin()
                delay(600)
                service.opening(userId, collectionId)
                val failure =
                    runCatching {
                        withTimeout(5_000) {
                            service
                                .newest(userId, collectionId)
                                .onEach { if (!it.complete) resume.complete(Unit) }
                                .last()
                        }
                    }.exceptionOrNull()
                assertEquals(403, (failure as? InvalidStatusException)?.status)
                assertEquals(1, counts.get())
                assertEquals(1, fetches.get())
            } finally {
                resume.complete(Unit)
            }
        }

    @Test
    fun `A switched epoch cancels a claimed count draining after Back`() =
        runBlocking {
            val service = service()
            open(service)
            val start = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            onCount = {
                start.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }
            service.opening(userId, collectionId)
            withTimeout(5_000) { start.await() }
            assertFalse(service.newest(userId, collectionId).first().complete)
            delay(600)
            assertFalse(stopped.isCompleted)
            kid = KidContentGuard.Session("next", userId, "rules", 9)
            withTimeout(5_000) { stopped.await() }
            assertEquals(1, counts.get())
            assertEquals(1, fetches.get())
        }

    @Test
    fun `a click during a fetch joins even when the page subscribes after the reply`() =
        runBlocking {
            val service = service()
            open(service)
            members = members + titles(1)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            onFetch = {
                started.complete(Unit)
                release.await()
            }
            val first = async { open(service) }
            try {
                withTimeout(5_000) { started.await() }
                first.cancelAndJoin()
                val click = service.opening(userId, collectionId)
                release.complete(Unit)
                withTimeout(5_000) { service.awaitLoaded(userId, collectionId) }
                val page = service.opening(userId, collectionId)
                click.close()
                assertEquals(members.map { it.id }, newest(service))
                page.close()
                assertEquals(1, counts.get())
                assertEquals(2, fetches.get())

                // A different click after completion must validate again.
                assertEquals(members.map { it.id }, open(service))
                assertEquals(2, counts.get())
                assertEquals(2, fetches.get())
            } finally {
                release.complete(Unit)
                first.cancelAndJoin()
            }
        }

    @Test
    fun `a click during a denied count shares the denial even when subscribing after completion`() =
        runBlocking {
            val service = service()
            open(service)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            onCount = {
                started.complete(Unit)
                release.await()
                throw InvalidStatusException(403)
            }
            val original = async { runCatching { open(service) }.exceptionOrNull() }
            try {
                withTimeout(5_000) { started.await() }
                val handle = service.opening(userId, collectionId)
                release.complete(Unit)
                assertEquals(403, (original.await() as? InvalidStatusException)?.status)
                val failure = runCatching { newest(service) }.exceptionOrNull()
                handle.close()
                assertEquals(403, (failure as? InvalidStatusException)?.status)
                assertEquals(1, counts.get())
                assertEquals(1, fetches.get())
            } finally {
                release.complete(Unit)
                original.cancelAndJoin()
            }
        }

    @Test
    fun `Back and reopen after handoff joins the sent replacement without another count or bulk`() =
        runBlocking {
            val service = service()
            open(service)
            val file = File(tmp.root, "streaming-collections/${userId}_$collectionId.json")
            withTimeout(5_000) { while (!file.exists()) delay(5) }
            members = members + titles(1)
            val start = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            onFetch = {
                start.complete(Unit)
                resume.await()
            }
            val old = async(start = CoroutineStart.UNDISPATCHED) { open(service) }
            try {
                withTimeout(5_000) { start.await() }
                old.cancelAndJoin()
                delay(600)
                val reopened = async(start = CoroutineStart.UNDISPATCHED) { open(service) }
                resume.complete(Unit)
                assertEquals(members.map { it.id }, withTimeout(5_000) { reopened.await() })
                assertEquals(1, counts.get())
                assertEquals(2, fetches.get()) // Initial snapshot and its one replacement.
            } finally {
                resume.complete(Unit)
            }
        }

    @Test
    fun `A sent foreground request can finish and save after Back`() =
        runBlocking {
            val original = service()
            val start = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            onFetch = {
                start.complete(Unit)
                resume.await()
            }
            val old = async(start = CoroutineStart.UNDISPATCHED) { open(original) }
            try {
                withTimeout(5_000) { start.await() }
                old.cancelAndJoin()
                delay(600)
            } finally {
                resume.complete(Unit)
            }
            val file = File(tmp.root, "streaming-collections/${userId}_$collectionId.json")
            withTimeout(5_000) { while (!file.exists()) delay(5) }
            assertEquals(members.map { it.id }, open(service()))
            assertEquals(1, fetches.get())
        }

    @Test
    fun `A switched epoch cancels an abandoned sent request and saves no old data`() =
        runBlocking {
            val service = service()
            val start = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            onFetch = {
                start.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }
            val result = async(start = CoroutineStart.UNDISPATCHED) { open(service) }
            withTimeout(5_000) { start.await() }
            result.cancelAndJoin()
            delay(600)
            kid = KidContentGuard.Session("next", userId, "rules", 9)
            withTimeout(5_000) { stopped.await() }
            assertTrue(!File(tmp.root, "streaming-collections/${userId}_$collectionId.json").exists())
            assertEquals(1, fetches.get())
        }

    @Test
    fun `Denied checks never serve saved titles or fall through to a second request`() =
        runBlocking {
            for (status in listOf(401, 403, 404)) {
                val service = service()
                members = titles(members.size + 1)
                onCount = {}
                open(service)
                val checks = counts.get()
                val full = fetches.get()
                onCount = { throw InvalidStatusException(status) }
                val failure = runCatching { open(service) }.exceptionOrNull()
                assertEquals(status, (failure as? InvalidStatusException)?.status)
                assertEquals(checks + 1, counts.get())
                assertEquals(full, fetches.get())
            }
        }

    @Test
    fun `A transient outage uses one check for an adult with a valid snapshot`() =
        runBlocking {
            val service = service()
            val before = open(service)
            onCount = { throw java.io.IOException() }
            assertEquals(before, open(service))
            assertEquals(1, counts.get())
            assertEquals(1, fetches.get())
        }

    @Test
    fun `Only a refusal takes a list away from an adult, not a busy server or a dropped connection`() =
        runBlocking {
            val service = service()
            val before = open(service)
            val failures =
                listOf(
                    InvalidStatusException(503),
                    InvalidStatusException(429),
                    InvalidStatusException(400),
                    javax.net.ssl.SSLException("fixture"),
                    SecureConnectionException("fixture", javax.net.ssl.SSLException("fixture")),
                )
            failures.forEach { failure ->
                onCount = { throw failure }
                assertEquals(before, open(service))
            }
            assertEquals(failures.size, counts.get())
            assertEquals(1, fetches.get())
        }

    @Test
    fun `A kid session still gets no list when its count is turned away`() =
        runBlocking {
            kid = KidContentGuard.Session("kid", userId, "rules", 7)
            val service = service()
            open(service)
            val saved = File(tmp.root, "streaming-collections/${userId}_$collectionId.json")
            withTimeout(5_000) { while (!saved.exists()) delay(5) }
            for (failure in listOf(InvalidStatusException(429), javax.net.ssl.SSLException("fixture"))) {
                onCount = { throw failure }
                assertTrue(runCatching { open(service) }.isFailure)
            }
            assertEquals(2, counts.get())
            assertEquals(1, fetches.get())
        }

    @Test
    fun `A slow count shows the saved list first and confirms it afterwards`() =
        runBlocking {
            saveForAdult()
            val service = impatient()
            val answer = CompletableDeferred<Unit>()
            onCount = { answer.await() }
            service.opening(userId, collectionId)
            val shown =
                withTimeout(5_000) {
                    service
                        .newest(userId, collectionId)
                        .onEach { if (it.complete) answer.complete(Unit) }
                        .toList()
                        .filter { it.complete }
                }
            assertEquals(2, shown.size)
            shown.forEach { list -> assertEquals(members.map { it.id }, list.items.map { it.id }) }
            // No button may build on it before the server has answered
            assertNull(shown.first().reusable)
            assertTrue(requireNotNull(shown.last().reusable)())
            assertEquals(1, counts.get())
            assertEquals(0, fetches.get())
        }

    @Test
    fun `A late count that differs replaces the list on screen`() =
        runBlocking {
            saveForAdult()
            val old = members.map { it.id }
            members = members + titles(1)
            val service = impatient()
            val answer = CompletableDeferred<Unit>()
            onCount = { answer.await() }
            service.opening(userId, collectionId)
            val shown =
                withTimeout(5_000) {
                    service
                        .newest(userId, collectionId)
                        .onEach { if (it.complete) answer.complete(Unit) }
                        .toList()
                        .filter { it.complete }
                }
            assertEquals(listOf(old, members.map { it.id }), shown.map { list -> list.items.map { it.id } })
            assertEquals(members.map { it.id }, newest(service))
            assertEquals(1, counts.get())
            assertEquals(1, fetches.get())
        }

    @Test
    fun `A late refusal takes the list away for good`() =
        runBlocking {
            for (status in listOf(401, 403)) {
                val file = saveForAdult()
                val service = impatient()
                val answer = CompletableDeferred<Unit>()
                onCount = {
                    answer.await()
                    throw InvalidStatusException(status)
                }
                service.opening(userId, collectionId)
                var shown = 0
                val failure =
                    runCatching {
                        withTimeout(5_000) {
                            service
                                .newest(userId, collectionId)
                                .onEach {
                                    if (it.complete) {
                                        shown++
                                        answer.complete(Unit)
                                    }
                                }.last()
                        }
                    }.exceptionOrNull()
                assertEquals(status, (failure as? InvalidStatusException)?.status)
                assertEquals(1, shown)
                assertEquals(0, service.listsInMemory())
                assertFalse(file.exists())
                assertEquals(0, fetches.get())
                onCount = {}
            }
        }

    @Test
    fun `A list saved on another server or under another policy waits for the server`() =
        runBlocking {
            saveForAdult()
            for (repository in listOf(signedIn(server = UUID.randomUUID()), signedIn(access = policy.copy(enableAllChannels = false)))) {
                val service = impatient(repository)
                val answer = CompletableDeferred<Unit>()
                onCount = { answer.await() }
                service.opening(userId, collectionId)
                val complete = AtomicInteger()
                val page =
                    async {
                        service
                            .newest(userId, collectionId)
                            .onEach { if (it.complete) complete.incrementAndGet() }
                            .last()
                    }
                delay(400)
                assertEquals(0, complete.get())
                answer.complete(Unit)
                assertEquals(members.map { it.id }, withTimeout(5_000) { page.await() }.items.map { it.id })
                service.awaitLoaded(userId, collectionId)
            }
        }

    @Test
    fun `A ranking the server would not give is a failure, not an empty list`() =
        runBlocking {
            val rows = mockk<JustWatchRowService>()
            val service = service(rows)
            open(service)
            val netflix = requireNotNull(StreamingCollections.justWatch("Netflix"))
            // Nothing else can rank this one
            val serverOnly = StreamingCollections.JustWatchLists("fbo", emptyList())
            for ((lists, failure) in listOf(
                netflix to InvalidStatusException(429),
                netflix to InvalidStatusException(403),
                serverOnly to java.io.IOException("fixture"),
            )) {
                coEvery { rows.serviceRanking(userId, lists.code, any()) } throws failure
                val thrown =
                    runCatching {
                        service.rankedProgress(userId, collectionId, lists, StreamingQuickList.POPULAR, GetItemsFilter())
                    }.exceptionOrNull()
                assertEquals(failure::class, thrown?.let { it::class })
            }
            assertEquals(1, fetches.get())
        }

    @Test
    fun `A profile change during validation discards the result`() =
        runBlocking {
            val service = service()
            kid = KidContentGuard.Session("fixture", userId, "rules", 8)
            open(service)
            onCount = { kid = KidContentGuard.Session("fixture", userId, "rules", 9) }
            assertTrue(runCatching { open(service) }.isFailure)
            assertEquals(1, counts.get())
        }

    @Test
    fun `Switching types keeps the same ordered snapshot with no new request`() =
        runBlocking {
            members = titles(1737) + titles(559).map { it.copy(type = BaseItemKind.SERIES) }
            val service = service()
            val all = open(service)
            repeat(4) {
                for (type in listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES)) {
                    val selected = service.newest(userId, collectionId, listOf(type)).last()
                    assertEquals(2296, selected.memberTotal)
                    assertEquals(members.filter { it.type == type }.map { it.id }, selected.items.map { it.id })
                }
                assertEquals(all, newest(service))
            }
            assertEquals(2296, all.size)
            assertEquals(1, fetches.get())
            assertEquals(0, counts.get())
        }

    @Test
    fun `a late status check skips only the edited title even after a fresh check`() =
        runBlocking {
            val service = service()
            open(service)
            val first = members[0].id
            val other = members[1].id
            val watched =
                UserItemDataDto(playbackPositionTicks = 0L, playCount = 1, isFavorite = false, played = true, key = "a", itemId = first)
            val stale = watched.copy(playCount = 0, played = false)
            val otherStatus = watched.copy(key = "b", itemId = other)
            val epoch = guard.epoch()
            val before = service.statusRevision()
            service.userDataChanged(userId, first, watched)
            val reusable = requireNotNull(service.newest(userId, collectionId).last().reusable)

            val late = mapOf(first to stale, other to otherStatus)
            assertEquals(mapOf(other to otherStatus), service.statusRechecked(userId, late, before, epoch))
            val shown = service.newest(userId, collectionId).last().items
            assertEquals(watched, shown[0].data.userData)
            assertEquals(otherStatus, shown[1].data.userData)

            // A check sent after the edit may update it, without letting an older reply through.
            val fresh = mapOf(first to watched.copy(isFavorite = true))
            assertEquals(fresh, service.statusRechecked(userId, fresh, service.statusRevision(), epoch))
            assertTrue(service.statusRechecked(userId, mapOf(first to stale), before, epoch).isEmpty())
            assertEquals(
                fresh[first],
                service
                    .newest(userId, collectionId)
                    .last()
                    .items[0]
                    .data.userData,
            )
            assertTrue(reusable())
            assertEquals(1, fetches.get())
            assertEquals(0, counts.get())
        }

    @Test
    fun `a status reply cannot cross a session change`() {
        val service = service()
        val id = members.first().id
        val data =
            UserItemDataDto(playbackPositionTicks = 0L, playCount = 1, isFavorite = true, played = true, key = "a", itemId = id)
        val epoch = guard.epoch()
        val before = service.statusRevision()
        kid = KidContentGuard.Session("fixture", userId, "rules", epoch + 1)
        assertTrue(service.statusRechecked(userId, mapOf(id to data), before, epoch).isEmpty())
    }

    @Test
    fun `reusing a ranking requires the same saved order, marks and membership check`() =
        runBlocking {
            val rows = mockk<JustWatchRowService>()
            val service = service(rows)
            val provider = requireNotNull(StreamingCollections.justWatch("Netflix"))
            val list = StreamingQuickList.TOP_10
            var fresh = true
            members = titles(10) + titles(11).map { it.copy(type = BaseItemKind.SERIES) }
            coEvery { rows.serviceRanking(userId, provider.code, list) } answers {
                JustWatchRowService.ServiceRanking(members.map { it.id }) { fresh }
            }
            open(service)
            val ranked = service.rankedProgress(userId, collectionId, provider, list, GetItemsFilter())
            assertEquals(members.map { it.id }, ranked.items.map { it.id })
            val shows = GetItemsFilter(includeItemTypes = listOf(BaseItemKind.SERIES))
            assertEquals(members.drop(10).take(10).map { it.id }, service.items(userId, collectionId, provider, list, shows).map { it.id })
            val valid = requireNotNull(ranked.reusable)
            assertTrue(valid())
            fresh = false
            assertFalse(valid())
            val first = members.first().id
            val beforeMark = requireNotNull(service.newest(userId, collectionId).last().reusable)
            val data =
                UserItemDataDto(playbackPositionTicks = 0L, playCount = 1, isFavorite = true, played = true, key = "test", itemId = first)
            // The page overlays its own batched status response and keeps all buttons usable.
            service.statusRechecked(userId, mapOf(first to data), service.statusRevision(), guard.epoch())
            assertTrue(beforeMark())
            assertTrue(
                service
                    .newest(userId, collectionId)
                    .last()
                    .items
                    .first()
                    .data.userData
                    ?.played == true,
            )
            service.userDataChanged(userId, first, data)
            assertFalse(beforeMark())
            val marked = service.newest(userId, collectionId).last()
            assertTrue(
                marked.items
                    .first()
                    .data.userData
                    ?.isFavorite == true,
            )
            val beforeCheck = requireNotNull(marked.reusable)
            onCount = { throw InvalidStatusException(403) }
            val check = service.opening(userId, collectionId)
            assertFalse(beforeCheck())
            assertEquals(403, (runCatching { newest(service) }.exceptionOrNull() as? InvalidStatusException)?.status)
            check.close()
            assertFalse(beforeCheck())
            assertEquals(1, fetches.get())
            assertEquals(1, counts.get())
        }

    @Test
    fun compareWarmTypeSelectionOnTheSameSnapshot() =
        runBlocking {
            members = titles(1737) + titles(559).map { it.copy(type = BaseItemKind.SERIES) }
            val service = service()
            open(service)
            val selections = listOf(listOf(BaseItemKind.MOVIE), listOf(BaseItemKind.SERIES), null)
            val ids = selections.map { types -> members.filter { types == null || it.type in types }.map { it.id } }

            suspend fun sample(partitioned: Boolean): Long {
                var elapsed = 0L
                for ((index, types) in selections.withIndex()) {
                    val start = System.nanoTime()
                    val all = service.newest(userId, collectionId, if (partitioned) types else null).last().items
                    val shown = if (partitioned || types == null) all else all.filter { it.type in types }
                    elapsed += System.nanoTime() - start
                    assertEquals(ids[index], shown.map { it.id })
                }
                return elapsed
            }
            repeat(14) { pair ->
                val oldFirst = pair % 2 == 0
                val first = sample(!oldFirst)
                val second = sample(oldFirst)
                if (pair >= 4) {
                    println(
                        "warm_types pair=${pair - 4} old_ns=${if (oldFirst) first else second} new_ns=${if (oldFirst) second else first}",
                    )
                }
            }
            assertEquals(1, fetches.get())
            assertEquals(0, counts.get())
        }

    @Test
    fun `Bulk fetch omits OVERVIEW and Progress exposes pre-partitioned byType with shared references`() =
        runBlocking {
            members = titles(4) + titles(3).map { it.copy(type = BaseItemKind.SERIES) }
            val service = service()
            open(service)
            val bulkFields = requireNotNull(lastBulkRequest?.fields)
            assertFalse(ItemFields.OVERVIEW in bulkFields)
            assertTrue(ItemFields.PROVIDER_IDS in bulkFields)
            val progress = service.newest(userId, collectionId).last()
            val byType = requireNotNull(progress.byType)
            assertEquals(4, byType[BaseItemKind.MOVIE]?.size)
            assertEquals(3, byType[BaseItemKind.SERIES]?.size)
            assertSame(progress.items[0], byType[BaseItemKind.MOVIE]?.first())
            assertSame(progress.items[4], byType[BaseItemKind.SERIES]?.first())
        }

    @Test
    fun `Opening preflights lightweight streaming header for verified adult with trimmed fields`() =
        runBlocking {
            seedAdultTile()
            val repo = repository()
            val service = service(serverRepository = repo)
            val handle = service.opening(userId, collectionId) as StreamingQuickListService.Opening
            val header = withTimeout(5_000) { requireNotNull(handle.header).await() }
            assertNotNull(header)
            assertEquals(collectionId, header?.id)
            assertNull(header?.data?.childCount)
            val req = requireNotNull(lastHeaderRequest)
            assertTrue(ItemFields.TAGS in req.fields.orEmpty())
            assertTrue(ItemFields.GENRES in req.fields.orEmpty())
            assertTrue(ItemFields.TAGLINES in req.fields.orEmpty())
            assertTrue(ItemFields.OVERVIEW in req.fields.orEmpty())
            assertFalse(ItemFields.CHILD_COUNT in req.fields.orEmpty())
            assertFalse(ItemFields.SORT_NAME in req.fields.orEmpty())
            assertFalse(ItemFields.ETAG in req.fields.orEmpty())
            assertFalse(ItemFields.PROVIDER_IDS in req.fields.orEmpty())
            assertEquals(1, headerFetches.get())
            assertEquals(members.map { it.id }, newest(service))
            handle.close()
        }

    @Test
    fun `prevalidateFocused joins in-flight calls and caches for 12s while enforcing cooldown and freshness`() =
        runBlocking {
            seedAdultTile()
            val repo = repository()
            var clockNanos = 1_000_000_000L
            val service = service(serverRepository = repo).apply { nanoTime = { clockNanos } }

            // 1) In-flight join: clicking OK while prevalidation is running shares the exact calls (0 duplicates).
            val countStarted = CompletableDeferred<Unit>()
            val headerStarted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            onCount = {
                countStarted.complete(Unit)
                release.await()
            }
            onHeader = {
                headerStarted.complete(Unit)
                release.await()
            }
            try {
                service.prevalidateFocused(collectionId)
                withTimeout(5_000) {
                    countStarted.await()
                    headerStarted.await()
                }
                val joinedHandle = service.opening(userId, collectionId) as StreamingQuickListService.Opening
                val page = async(start = CoroutineStart.UNDISPATCHED) { newest(service) }
                release.complete(Unit)
                assertEquals(collectionId, withTimeout(5_000) { joinedHandle.header?.await()?.id })
                assertEquals(members.map { it.id }, page.await())
                joinedHandle.close()
                service.awaitPrevalidation()
                assertEquals(1, counts.get())
                assertEquals(1, headerFetches.get())
                assertEquals(0, fetches.get())
            } finally {
                release.complete(Unit)
            }

            // 2) Within 12s: repeat prevalidateFocused respects cooldown (0 extra HTTP), and opening hits cache (0 HTTP)!
            onCount = {}
            onHeader = {}
            clockNanos += 5_000_000_000L
            service.prevalidateFocused(collectionId)
            service.awaitPrevalidation()
            assertEquals(1, counts.get())
            assertEquals(1, headerFetches.get())
            val cachedHandle = service.opening(userId, collectionId) as StreamingQuickListService.Opening
            assertEquals(collectionId, withTimeout(5_000) { cachedHandle.header?.await()?.id })
            assertEquals(members.map { it.id }, newest(service))
            cachedHandle.close()
            assertEquals(1, counts.get())
            assertEquals(1, headerFetches.get())
            assertEquals(0, fetches.get())

            // 3) HomeFreshness change invalidates cached prevalidation immediately.
            HomeFreshness.changed()
            val freshHandle = service.opening(userId, collectionId) as StreamingQuickListService.Opening
            assertEquals(collectionId, withTimeout(5_000) { freshHandle.header?.await()?.id })
            assertEquals(members.map { it.id }, newest(service))
            freshHandle.close()
            assertEquals(2, counts.get())
            assertEquals(2, headerFetches.get())
        }

    @Test
    fun `prevalidateFocused is a strict no-op for kids, unknown profiles and controlServiceCache`() =
        runBlocking {
            seedAdultTile()
            val repo = repository()
            val user = requireNotNull(repo.currentUser)
            val service = service(serverRepository = repo)

            for (state in listOf(PolicyState.KID, PolicyState.UNKNOWN)) {
                every { repo.currentUser } returns user.copy(policyState = state)
                service.prevalidateFocused(collectionId)
                service.awaitPrevalidation()
            }
            every { repo.currentUser } returns user.copy(maxParentalRating = 10)
            service.prevalidateFocused(collectionId)
            service.awaitPrevalidation()

            every { repo.currentUser } returns user
            PerfTrace.controlServiceCache = true
            try {
                service.prevalidateFocused(collectionId)
                service.awaitPrevalidation()
            } finally {
                PerfTrace.controlServiceCache = false
            }

            assertEquals(0, counts.get())
            assertEquals(0, headerFetches.get())
            assertEquals(0, fetches.get())
        }

    @Test
    fun `cancelPrevalidation cancels an in-flight unclaimed prevalidation immediately`() =
        runBlocking {
            seedAdultTile()
            val repo = repository()
            val service = service(serverRepository = repo)
            val started = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            onCount = {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }
            service.prevalidateFocused(collectionId)
            withTimeout(5_000) { started.await() }
            service.cancelPrevalidation()
            withTimeout(5_000) { stopped.await() }
            assertEquals(1, counts.get())
        }

    @Test
    fun `prebuildRankings builds POPULAR, TRENDING and TOP_10 from resident snapshot without extra bulk calls`() =
        runBlocking {
            val rows = mockk<JustWatchRowService>()
            val provider = requireNotNull(StreamingCollections.justWatch("Netflix"))
            members = titles(5) + titles(5).map { it.copy(type = BaseItemKind.SERIES) }
            val reversed = members.map { it.id }.reversed()
            coEvery { rows.serviceRanking(userId, provider.code, any()) } returns
                JustWatchRowService.ServiceRanking(reversed) { true }
            val service = service(rows = rows)
            open(service)
            val built = service.prebuildRankings(userId, collectionId, provider)
            assertEquals(setOf(StreamingQuickList.POPULAR, StreamingQuickList.TRENDING, StreamingQuickList.TOP_10), built.keys)
            assertEquals(reversed, built[StreamingQuickList.POPULAR]?.items?.map { it.id })
            assertEquals(1, fetches.get())
            assertEquals(0, counts.get())
        }

    private fun titles(count: Int) = List(count) { BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.MOVIE) }
}
