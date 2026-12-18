package com.github.damontecres.wholphin.services

import android.content.Context
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.CurrentUser
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinServer
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.ui.components.CollectionIndex
import com.github.damontecres.wholphin.ui.successQueryResult
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.SyncPlayUserAccessType
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.jellyfin.sdk.model.api.UserPolicy
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID

/** Adult-only partitioned WPC1 disk cache and post-Home prewarm for Collections. */
@OptIn(ExperimentalCoroutinesApi::class)
class SavedCollectionsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private val epoch = MutableStateFlow(1L)
    private val api = mockk<ApiClient>(relaxed = true)
    private val serverRepository = mockk<ServerRepository>(relaxed = true)
    private val kidContentGuard = mockk<KidContentGuard>()
    private val imageUrlService = mockk<ImageUrlService>(relaxed = true)
    private lateinit var context: Context
    private lateinit var store: SavedCollections

    private var now = 10 * 24 * 60 * 60 * 1000L
    private val serverId = UUID.randomUUID()
    private val folderId = UUID.randomUUID()
    private val server = JellyfinServer(serverId, "WeaselPlex", "https://example.org", null)
    private val adult =
        JellyfinUser(
            rowId = 3,
            id = UUID.randomUUID(),
            name = "Ana",
            serverId = serverId,
            accessToken = "adult-token",
            policyState = PolicyState.ADULT,
            maxParentalRating = null,
        )
    private val adultPolicy = realUserPolicy()
    private val snapshotFile
        get() = File(tempFolder.root, "saved-collections/${serverId}_${adult.id}_${adult.rowId}_$folderId.wpc")

    private fun realUserPolicy(
        isDisabled: Boolean = false,
        maxParentalRating: Int? = null,
        enableAllFolders: Boolean = true,
        isAdministrator: Boolean = false,
    ) = UserPolicy(
        isAdministrator = isAdministrator,
        isHidden = false,
        isDisabled = isDisabled,
        maxParentalRating = maxParentalRating,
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
        enableAllFolders = enableAllFolders,
        invalidLoginAttemptCount = 0,
        loginAttemptsBeforeLockout = 3,
        maxActiveSessions = 0,
        enablePublicSharing = false,
        remoteClientBitrateLimit = 0,
        authenticationProviderId = "default",
        passwordResetProviderId = "default",
        syncPlayAccess = SyncPlayUserAccessType.NONE,
    )

    private fun boxSet(
        index: Int,
        group: String,
        childCount: Int? = index + 1,
        played: Boolean = index % 2 == 0,
    ): BaseItemDto {
        val id = UUID(0, 100L + index)
        return BaseItemDto(
            id = id,
            type = BaseItemKind.BOX_SET,
            name = "Collection %03d".format(index),
            sortName = "sort-%03d".format(index),
            overview = "Long overview text that should be stripped before saving",
            canDelete = true,
            childCount = childCount,
            tags = listOf(CollectionGroups.tag(group)),
            userData =
                UserItemDataDto(
                    playbackPositionTicks = 0,
                    playCount = if (played) 1 else 0,
                    isFavorite = index % 3 == 0,
                    played = played,
                    key = "k-$index",
                    itemId = id,
                ),
        )
    }

    private fun buildIndex(
        items: List<BaseItemDto>,
        useSeries: Boolean = true,
    ): CollectionIndex = CollectionIndex.build(CollectionGroups.buckets(items, true), useSeries, null)

    private fun bindActiveSession(
        user: JellyfinUser = adult,
        policy: UserPolicy? = adultPolicy,
    ) {
        val dto =
            mockk<UserDto> {
                every { id } returns user.id
                every { this@mockk.policy } returns policy
            }
        every { serverRepository.currentUser } returns user
        every { serverRepository.currentUserDto } returns dto
        every { serverRepository.currentServer } returns server
    }

    @Before
    fun setUp() {
        WholphinDispatchers.configure(testDispatcher)
        context =
            mockk {
                every { cacheDir } returns tempFolder.root
                every { resources } returns null
            }
        every { serverRepository.sessionEpoch } returns epoch
        coEvery { kidContentGuard.currentPolicy() } returns null
        bindActiveSession()
        store =
            SavedCollections(
                context = context,
                api = api,
                serverRepository = serverRepository,
                kidContentGuard = kidContentGuard,
                imageUrlService = imageUrlService,
            ).apply {
                clock = { now }
                prewarmNetworkDelayMs = 0L
            }
        mockkObject(GetItemsRequestHandler)
    }

    @After
    fun tearDown() {
        WholphinDispatchers.reset()
        unmockkObject(GetItemsRequestHandler)
    }

    @Test
    fun `WPC1 round trip strips overview sortName and canDelete while keeping counts marks and groups`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(PerfFeatures.collections)
            val firstGroup = List(10) { boxSet(it, CollectionGroups.firstGroup) }
            val sports = List(30) { boxSet(10 + it, "Sports") }
            val index = buildIndex(firstGroup + sports)

            store.write(adult, folderId, adultPolicy, index, useSeriesForPrimary = true) { true }
            assertTrue(snapshotFile.exists())

            // Verify binary header starts with WPC1 magic.
            val raw = snapshotFile.readBytes()
            assertEquals(SavedCollections.MAGIC, ByteBuffer.wrap(raw).int)

            // Preview read returns ONLY the opening first group (10 items) plus collectionGroups, with deferredTail.
            val preview = requireNotNull(store.readCandidate(adult, folderId, adultPolicy, useSeriesForPrimary = true, preview = true))
            assertEquals(10, preview.items.size)
            assertEquals(listOf(CollectionGroups.firstGroup, "Sports"), preview.collectionGroups)
            assertNotNull(preview.deferredTail)
            assertTrue(preview.items.all { it.overview == null && it.sortName == null && it.canDelete == null })
            assertEquals(firstGroup.map { it.childCount }, preview.items.map { it.childCount })
            assertEquals(firstGroup.map { it.userData }, preview.items.map { it.userData })

            // Completing the tail returns all 40 items in order and consumes deferredTail once.
            val fullFromPreview = requireNotNull(store.remainingItems(preview, adult, folderId, adultPolicy, useSeriesForPrimary = true))
            assertEquals(40, fullFromPreview.size)
            assertEquals((firstGroup + sports).map { it.id }, fullFromPreview.map { it.id })
            assertNull(store.remainingItems(preview, adult, folderId, adultPolicy, useSeriesForPrimary = true))

            // Full read returns all 40 slim items directly.
            val full = requireNotNull(store.read(adult, folderId, adultPolicy, useSeriesForPrimary = true))
            assertEquals(fullFromPreview, full.items)
        }

    @Test
    fun `strict scoping rejects mismatched server user row folder policy version displayOrder useSeries and age`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(PerfFeatures.collections)
            val index = buildIndex(List(5) { boxSet(it, "Sports") })
            store.write(adult, folderId, adultPolicy, index, useSeriesForPrimary = true) { true }

            assertNotNull(store.read(adult, folderId, adultPolicy, useSeriesForPrimary = true))
            assertNull(store.read(adult.copy(serverId = UUID.randomUUID()), folderId, adultPolicy, useSeriesForPrimary = true))
            assertNull(store.read(adult.copy(id = UUID.randomUUID()), folderId, adultPolicy, useSeriesForPrimary = true))
            assertNull(store.read(adult.copy(rowId = 99), folderId, adultPolicy, useSeriesForPrimary = true))
            assertNull(store.read(adult, UUID.randomUUID(), adultPolicy, useSeriesForPrimary = true))
            assertNull(store.read(adult, folderId, adultPolicy, useSeriesForPrimary = false))

            // Any UserPolicy change alters SHA-256 policyHash and invalidates the snapshot.
            val changedPolicy = realUserPolicy(isAdministrator = true)
            assertNotEquals(SavedCollections.policyHash(adultPolicy), SavedCollections.policyHash(changedPolicy))
            assertNull(store.read(adult, folderId, changedPolicy, useSeriesForPrimary = true))

            // Version code or display order version mismatch rejects the snapshot.
            val wrongVersion =
                SavedCollections.Saved(
                    serverId = serverId.toString(),
                    userId = adult.id.toString(),
                    profileRowId = adult.rowId,
                    folderId = folderId.toString(),
                    policyHash = SavedCollections.policyHash(adultPolicy),
                    versionCode = BuildConfig.VERSION_CODE + 1,
                    displayOrderVersion = SavedCollections.DISPLAY_ORDER_VERSION,
                    useSeriesForPrimary = true,
                    savedAt = now,
                    collectionGroups = listOf("Sports"),
                    items = listOf(boxSet(0, "Sports")),
                )
            store.writeRaw(wrongVersion) { true }
            assertNull(store.read(adult, folderId, adultPolicy, useSeriesForPrimary = true))

            store.writeRaw(
                wrongVersion.copy(
                    versionCode = BuildConfig.VERSION_CODE,
                    displayOrderVersion =
                        SavedCollections.DISPLAY_ORDER_VERSION + 1,
                ),
            ) {
                true
            }
            assertNull(store.read(adult, folderId, adultPolicy, useSeriesForPrimary = true))

            // Valid write then expire past MAX_AGE -> miss AND deleted.
            store.write(adult, folderId, adultPolicy, index, useSeriesForPrimary = true) { true }
            assertTrue(snapshotFile.exists())
            now += SavedCollections.MAX_AGE.inWholeMilliseconds + 1
            assertNull(store.read(adult, folderId, adultPolicy, useSeriesForPrimary = true))
            assertFalse(snapshotFile.exists())
        }

    @Test
    fun `corrupt CRC truncated file tampered tail or oversized file are rejected and deleted`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(PerfFeatures.collections)
            val items = List(35) { boxSet(it, "Sports") }
            val index = buildIndex(items)
            store.write(adult, folderId, adultPolicy, index, useSeriesForPrimary = true) { true }
            val validBytes = snapshotFile.readBytes()

            // Flip a byte inside the payload (breaks CRC32).
            val corrupted = validBytes.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
            // Truncated header and truncated body.
            val truncatedHeader = validBytes.copyOf(8)
            val truncatedBody = validBytes.copyOf(validBytes.size - 1)
            // Oversized file.
            val oversized = ByteArray(SavedCollections.MAX_FILE_BYTES + 1)

            for (bad in listOf(corrupted, truncatedHeader, truncatedBody, oversized)) {
                snapshotFile.parentFile?.mkdirs()
                snapshotFile.writeBytes(bad)
                assertNull(store.read(adult, folderId, adultPolicy, useSeriesForPrimary = true))
                assertFalse(snapshotFile.exists())
            }
        }

    @Test
    fun `kid unknown restricted or guarded profiles never read or write and purge existing snapshots`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(PerfFeatures.collections)
            val index = buildIndex(List(4) { boxSet(it, "Sports") })

            // Write valid adult snapshot first.
            store.write(adult, folderId, adultPolicy, index, useSeriesForPrimary = true) { true }
            store.putMemory(epoch.value, adult, folderId, adultPolicy, useSeriesForPrimary = true, index = index, fromDisk = false)
            assertTrue(snapshotFile.exists())
            assertNotNull(store.getMemory(epoch.value, adult, folderId, adultPolicy, useSeriesForPrimary = true))

            // Kid profile cannot read and purges the snapshot.
            val kid = adult.copy(policyState = PolicyState.KID, maxParentalRating = 10)
            val kidPolicy = realUserPolicy(maxParentalRating = 10)
            assertNull(store.read(kid, folderId, kidPolicy, useSeriesForPrimary = true))
            assertFalse(snapshotFile.exists())
            assertNull(store.getMemory(epoch.value, adult, folderId, adultPolicy, useSeriesForPrimary = true))

            // Kid profile cannot write.
            store.write(kid, folderId, kidPolicy, index, useSeriesForPrimary = true) { true }
            assertFalse(snapshotFile.exists())

            // Unknown profile cannot write or read.
            val unknown = adult.copy(policyState = PolicyState.UNKNOWN)
            store.write(unknown, folderId, adultPolicy, index, useSeriesForPrimary = true) { true }
            assertFalse(snapshotFile.exists())
            assertNull(store.read(unknown, folderId, adultPolicy, useSeriesForPrimary = true))

            // Disabled policy cannot write and purges existing snapshot.
            store.write(adult, folderId, adultPolicy, index, useSeriesForPrimary = true) { true }
            assertTrue(snapshotFile.exists())
            val disabledPolicy = realUserPolicy(isDisabled = true)
            assertNull(store.read(adult, folderId, disabledPolicy, useSeriesForPrimary = true))
            assertFalse(snapshotFile.exists())

            // Active KidContentGuard policy blocks read/write and purges existing snapshot.
            store.write(adult, folderId, adultPolicy, index, useSeriesForPrimary = true) { true }
            assertTrue(snapshotFile.exists())
            coEvery { kidContentGuard.currentPolicy() } returns KidContentGuard.Policy("kid", 10)
            assertNull(store.read(adult, folderId, adultPolicy, useSeriesForPrimary = true))
            assertFalse(snapshotFile.exists())
            store.write(adult, folderId, adultPolicy, index, useSeriesForPrimary = true) { true }
            assertFalse(snapshotFile.exists())
        }

    @Test
    fun `purgeUser and purgeServer isolate removal by profile row and server`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(PerfFeatures.collections)
            val index = buildIndex(List(3) { boxSet(it, "Sports") })
            val sameUserNewRow = adult.copy(rowId = 8)
            val otherServerUser = adult.copy(rowId = 9, serverId = UUID.randomUUID())

            store.write(adult, folderId, adultPolicy, index, useSeriesForPrimary = true) { true }
            store.write(sameUserNewRow, folderId, adultPolicy, index, useSeriesForPrimary = true) { true }
            store.write(otherServerUser, folderId, adultPolicy, index, useSeriesForPrimary = true) { true }

            // Purging specific profileRowId leaves the other incarnation intact.
            store.purgeUser(adult.serverId, adult.id, adult.rowId)
            assertNull(store.read(adult, folderId, adultPolicy, useSeriesForPrimary = true))
            assertNotNull(store.read(sameUserNewRow, folderId, adultPolicy, useSeriesForPrimary = true))
            assertNotNull(store.read(otherServerUser, folderId, adultPolicy, useSeriesForPrimary = true))

            // Purging server removes all remaining snapshots on that server without touching otherServerUser.
            store.purgeServer(serverId)
            assertNull(store.read(sameUserNewRow, folderId, adultPolicy, useSeriesForPrimary = true))
            assertNotNull(store.read(otherServerUser, folderId, adultPolicy, useSeriesForPrimary = true))
        }

    @Test
    fun `prewarmAfterHome decodes fresh disk snapshot into memory with zero network calls`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin" && PerfFeatures.collections)
            val items = List(6) { boxSet(it, CollectionGroups.firstGroup) }
            store.write(adult, folderId, adultPolicy, buildIndex(items), useSeriesForPrimary = true) { true }

            store.prewarmAfterHome(this, CurrentUser(server, adult), folderId)
            advanceUntilIdle()

            val mem = store.getMemory(epoch.value, adult, folderId, adultPolicy, useSeriesForPrimary = true)
            assertNotNull(mem)
            assertTrue(mem!!.fromDisk)
            assertEquals(items.map { it.id }, mem.index.cards.map { it.id })
            coVerify(exactly = 0) { GetItemsRequestHandler.execute(any(), any()) }
        }

    @Test
    fun `prewarmAfterHome runs slim background fetch when cold or older than 6h and cancels on session change`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin" && PerfFeatures.collections && !PerfFeatures.benchmark)
            val items = List(4) { boxSet(it, CollectionGroups.firstGroup) }
            val captured = mutableListOf<GetItemsRequest>()
            coEvery { GetItemsRequestHandler.execute(api, capture(captured)) } returns successQueryResult(items)

            // Cold install (no disk snapshot): performs slim background fetch and saves to memory + disk.
            store.prewarmAfterHome(this, CurrentUser(server, adult), folderId)
            advanceUntilIdle()

            assertEquals(1, captured.size)
            val req = captured.single()
            assertEquals(adult.id, req.userId)
            assertEquals(folderId, req.parentId)
            assertEquals(listOf(BaseItemKind.BOX_SET), req.includeItemTypes)
            assertEquals(listOf(ItemFields.TAGS), req.fields)
            assertEquals(listOf(ImageType.PRIMARY), req.enableImageTypes)
            assertEquals(1, req.imageTypeLimit)
            assertEquals(false, req.enableUserData)
            assertNotNull(store.getMemory(epoch.value, adult, folderId, adultPolicy, useSeriesForPrimary = true))
            assertNotNull(store.read(adult, folderId, adultPolicy, useSeriesForPrimary = true))

            // Past PREWARM_REFRESH_AGE (6h): prewarm performs a fresh slim background fetch.
            now += SavedCollections.PREWARM_REFRESH_AGE.inWholeMilliseconds + 1
            store.prewarmAfterHome(this, CurrentUser(server, adult), folderId)
            advanceUntilIdle()
            assertEquals(2, captured.size)

            // Session change mid-fetch aborts without writing to memory or disk.
            store.purgeUser(adult.serverId, adult.id, adult.rowId)
            epoch.value++
            val inFlight = CompletableDeferred<Unit>()
            coEvery { GetItemsRequestHandler.execute(api, any()) } coAnswers {
                inFlight.await()
                successQueryResult(items)
            }
            store.prewarmAfterHome(this, CurrentUser(server, adult), folderId)
            advanceUntilIdle()
            epoch.value++
            inFlight.complete(Unit)
            advanceUntilIdle()
            assertFalse(snapshotFile.exists())
            assertNull(store.getMemory(epoch.value, adult, folderId, adultPolicy, useSeriesForPrimary = true))
        }

    @Test
    fun `prewarmAfterHome never runs for kid profiles and purges restricted user cache`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin" && PerfFeatures.collections)
            val index = buildIndex(List(3) { boxSet(it, "Sports") })
            store.write(adult, folderId, adultPolicy, index, useSeriesForPrimary = true) { true }
            assertTrue(snapshotFile.exists())

            val kid = adult.copy(policyState = PolicyState.KID, maxParentalRating = 10)
            val kidPolicy = realUserPolicy(maxParentalRating = 10)
            bindActiveSession(kid, kidPolicy)

            store.prewarmAfterHome(this, CurrentUser(server, kid), folderId)
            advanceUntilIdle()

            assertFalse(snapshotFile.exists())
            coVerify(exactly = 0) { GetItemsRequestHandler.execute(any(), any()) }
        }
}
