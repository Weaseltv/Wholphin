package com.github.damontecres.wholphin.ui.components

import android.content.Context
import android.widget.Toast
import androidx.lifecycle.SavedStateHandle
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.LibraryDisplayInfoDao
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.CollectionFolderFilter
import com.github.damontecres.wholphin.data.model.GetItemsFilter
import com.github.damontecres.wholphin.data.model.GetItemsFilterOverride
import com.github.damontecres.wholphin.data.model.JellyfinServer
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.services.CollectionGroups
import com.github.damontecres.wholphin.services.DeletedItem
import com.github.damontecres.wholphin.services.HomeFreshness
import com.github.damontecres.wholphin.services.LibraryDisplayInfoCache
import com.github.damontecres.wholphin.services.MediaManagementService
import com.github.damontecres.wholphin.services.NavDrawerItemState
import com.github.damontecres.wholphin.services.NavDrawerService
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.SavedCollections
import com.github.damontecres.wholphin.services.StreamingCollections
import com.github.damontecres.wholphin.services.StreamingServicesCache
import com.github.damontecres.wholphin.ui.main.settings.Library
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.successQueryResult
import com.github.damontecres.wholphin.ui.successResponse
import com.github.damontecres.wholphin.util.ApiRequestPager
import com.github.damontecres.wholphin.util.DataLoadingState
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import com.github.damontecres.wholphin.util.GetPersonsHandler
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import com.github.damontecres.wholphin.util.successValue
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.api.operations.UserLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Each endpoint is stubbed with a distinct total, so a returned index identifies which endpoint
 * produced it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CollectionFolderViewModelTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    private val mockApi = mockk<ApiClient>(relaxed = true)
    private val epoch = MutableStateFlow(0L)
    private val mockServerRepository = mockk<ServerRepository>(relaxed = true)
    private val mockMediaManagementService = mockk<MediaManagementService>(relaxed = true)
    private val mockUserLibraryApi = mockk<UserLibraryApi>()
    private val drawer = MutableStateFlow(NavDrawerItemState())
    private val mockNavDrawerService = mockk<NavDrawerService>(relaxed = true)
    private val mockLibraryDisplayInfoDao = mockk<LibraryDisplayInfoDao>(relaxed = true)
    private val mockKidContentGuard = mockk<KidContentGuard>(relaxed = true)
    private val toast = mockk<Toast>(relaxed = true)
    private lateinit var mockContext: Context
    private lateinit var libraryDisplayInfoCache: LibraryDisplayInfoCache
    private lateinit var savedCollectionsStore: SavedCollections
    private lateinit var streamingServicesCache: StreamingServicesCache

    private val itemsRequest = slot<GetItemsRequest>()

    private val libraryId = UUID.randomUUID()

    private var library =
        BaseItemDto(
            id = libraryId,
            type = BaseItemKind.COLLECTION_FOLDER,
            collectionType = CollectionType.MUSICVIDEOS,
        )

    @Before
    fun setUp() {
        WholphinDispatchers.configure(testDispatcher)
        mockkStatic(Toast::class)
        every { Toast.makeText(any(), any<CharSequence>(), any()) } returns toast

        mockContext =
            mockk(relaxed = true) {
                every { cacheDir } returns tempFolder.root
                every { resources } returns null
            }
        coEvery { mockKidContentGuard.currentPolicy() } returns null
        coEvery { mockKidContentGuard.sessionOf(mockApi) } returns null
        libraryDisplayInfoCache =
            LibraryDisplayInfoCache(mockLibraryDisplayInfoDao, CoroutineScope(testDispatcher)).apply {
                debounceMs = 0L
            }
        savedCollectionsStore =
            SavedCollections(
                context = mockContext,
                api = mockApi,
                serverRepository = mockServerRepository,
                kidContentGuard = mockKidContentGuard,
                imageUrlService = mockk(relaxed = true),
            )
        streamingServicesCache = StreamingServicesCache(mockKidContentGuard)

        every { mockApi.userLibraryApi } returns mockUserLibraryApi
        coEvery { mockUserLibraryApi.getItem(libraryId) } returns successResponse(library)

        // No current user, so no saved LibraryDisplayInfo is consulted
        every { mockServerRepository.sessionEpoch } returns epoch
        every { mockServerRepository.currentUser } returns null
        every { mockMediaManagementService.deletedItemFlow } returns MutableSharedFlow<DeletedItem>()
        // No drawer libraries unless a test lists one: the folder's details come first
        every { mockNavDrawerService.state } returns drawer
        // A member who never changed this page's sort or filter
        every { mockLibraryDisplayInfoDao.getItem(any<JellyfinUser>(), any<String>()) } returns null
        every { mockLibraryDisplayInfoDao.getItem(any<Int>(), any<String>()) } returns null

        // mockkObject spies by default, so every handler must be stubbed or the real one runs
        // against the relaxed ApiClient
        mockkObject(GetItemsRequestHandler)
        mockkObject(GetPersonsHandler)
        coEvery { GetItemsRequestHandler.execute(mockApi, capture(itemsRequest)) } returns
            successQueryResult(totalRecordCount = LIBRARY_ITEM_COUNT)
        coEvery { GetPersonsHandler.execute(mockApi, any()) } returns
            successQueryResult(totalRecordCount = PERSON_COUNT)
    }

    @After
    fun tearDown() {
        WholphinDispatchers.reset()
        unmockkStatic(Toast::class)
        unmockkObject(GetItemsRequestHandler)
        unmockkObject(GetPersonsHandler)
    }

    private fun createViewModel(
        filter: GetItemsFilter,
        recursive: Boolean = true,
        manageMedia: Boolean = false,
        savedState: SavedStateHandle = SavedStateHandle(),
        defaultViewOptions: ViewOptions = ViewOptionsSquare,
    ) = CollectionFolderViewModel(
        savedStateHandle = savedState,
        api = mockApi,
        context = mockContext,
        serverRepository = mockServerRepository,
        libraryDisplayInfoCache =
            LibraryDisplayInfoCache(mockLibraryDisplayInfoDao, CoroutineScope(testDispatcher)).apply {
                debounceMs = 0L
            },
        savedCollectionsStore = savedCollectionsStore,
        streamingServicesCache = streamingServicesCache,
        favoriteWatchManager = mockk(relaxed = true),
        backdropService = mockk(relaxed = true),
        navigationManager = mockk(relaxed = true),
        themeSongPlayer = mockk(relaxed = true),
        userPreferencesService = mockk(relaxed = true),
        mediaManagementService = mockMediaManagementService,
        streamChoiceService = mockk(relaxed = true),
        serverReportService = mockk(relaxed = true),
        filterOptionCache = mockk(relaxed = true),
        homeSettingsService = mockk(relaxed = true),
        navDrawerService = mockNavDrawerService,
        itemId = libraryId.toString(),
        initialSortAndDirection = null,
        recursive = recursive,
        collectionFilter = CollectionFolderFilter(filter = filter),
        useSeriesForPrimary = false,
        defaultViewOptions = defaultViewOptions,
        manageMedia = manageMedia,
    )

    @Test
    fun `Collections library queries all BoxSets with the member userId`() =
        runTest(testDispatcher) {
            val user = JellyfinUser(1, UUID.randomUUID(), "test member", UUID.randomUUID(), "test-token")
            every { mockServerRepository.currentUser } returns user
            library = library.copy(collectionType = CollectionType.BOXSETS)
            coEvery { mockUserLibraryApi.getItem(libraryId) } returns successResponse(library)
            val viewModel = createViewModel(GetItemsFilter())
            advanceUntilIdle()
            assertEquals(user.id, itemsRequest.captured.userId)
            assertEquals(libraryId, itemsRequest.captured.parentId)
            // WeaselPlex retains the library's BoxSet kind so the approved collection order
            // operates on collections rather than recursively including their media children.
            assertEquals(
                if (BuildConfig.FLAVOR == "weaselfin") listOf(BaseItemKind.BOX_SET) else null,
                itemsRequest.captured.includeItemTypes,
            )
            assertEquals(null, itemsRequest.captured.tags)
            assertTrue(viewModel.state.value.items is com.github.damontecres.wholphin.util.DataLoadingState.Success)
        }

    @Test
    fun `profile change during grouping query discards the old response before status lookup`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin")
            library = library.copy(collectionType = CollectionType.BOXSETS)
            coEvery { mockUserLibraryApi.getItem(libraryId) } returns successResponse(library)
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } coAnswers {
                epoch.value++
                successQueryResult(listOf(BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET)))
            }
            val viewModel = createViewModel(GetItemsFilter())
            advanceUntilIdle()
            assertTrue(viewModel.state.value.items !is com.github.damontecres.wholphin.util.DataLoadingState.Success)
            coVerify(exactly = 1) { GetItemsRequestHandler.execute(mockApi, any()) }
        }

    @Test
    fun `empty Collections needs neither a duplicate group query nor status lookup`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin")
            library = library.copy(collectionType = CollectionType.BOXSETS)
            coEvery { mockUserLibraryApi.getItem(libraryId) } returns successResponse(library)
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } returns successQueryResult()
            val viewModel = createViewModel(GetItemsFilter())
            advanceUntilIdle()
            assertEquals(
                0,
                viewModel.state.value.items.successValue
                    ?.size,
            )
            coVerify(exactly = 1) { GetItemsRequestHandler.execute(mockApi, any()) }
        }

    @Test
    fun `a direct BoxSet reply with only the library roots falls back to this folder with no foreign cards`() =
        runTest(testDispatcher) {
            val user = menuLibrary()
            val collection = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET)
            val calls = mutableListOf<GetItemsRequest>()
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } coAnswers {
                val request = secondArg<GetItemsRequest>()
                calls.add(request)
                when {
                    request.includeItemTypes != null -> successQueryResult(listOf(library))
                    request.enableUserData == false -> successQueryResult(listOf(library, collection))
                    else -> successQueryResult(listOf(collection.copy(childCount = 8)))
                }
            }
            val vm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            val card = requireNotNull(vm.state.value.items.successValue).filterNotNull().single()
            assertEquals(collection.id, card.id)
            assertEquals(8, card.data.childCount)
            assertEquals(3, calls.size)
            assertEquals(listOf(BaseItemKind.BOX_SET), calls.first().includeItemTypes)
            assertTrue(calls.drop(1).all { it.includeItemTypes == null })
            assertTrue(calls.all { it.parentId == libraryId && it.userId == user.id && it.recursive == false })
        }

    @Test
    fun `a favorite change keeps the remaining marks from an in-flight status pass`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin")
            library = library.copy(collectionType = CollectionType.BOXSETS)
            coEvery { mockUserLibraryApi.getItem(libraryId) } returns successResponse(library)
            val first = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET, tags = listOf(CollectionGroups.tag("Sports")))
            val second = first.copy(id = UUID.randomUUID())

            fun marked(
                item: BaseItemDto,
                favorite: Boolean,
            ) = item.copy(
                userData =
                    UserItemDataDto(
                        playbackPositionTicks = 0,
                        playCount = 0,
                        isFavorite = favorite,
                        played = !favorite,
                        key = "fixture",
                        itemId = item.id,
                    ),
            )
            coEvery { mockUserLibraryApi.getItem(first.id) } returns successResponse(marked(first, true))
            val resume = CompletableDeferred<Unit>()
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } coAnswers {
                if (secondArg<GetItemsRequest>().enableUserData == false) {
                    successQueryResult(listOf(first, second))
                } else {
                    resume.await()
                    successQueryResult(listOf(marked(first, false), marked(second, false)))
                }
            }
            val vm = createViewModel(GetItemsFilter())
            advanceUntilIdle()
            vm.setFavorite(0, first.id, true)
            vm.release()
            advanceUntilIdle()
            resume.complete(Unit)
            advanceUntilIdle()
            vm.onResumePage()
            advanceUntilIdle()
            val byId = requireNotNull(vm.state.value.items.successValue).filterNotNull().associateBy { it.id }
            assertEquals(
                true,
                byId
                    .getValue(first.id)
                    .data.userData
                    ?.isFavorite,
            )
            assertEquals(
                true,
                byId
                    .getValue(second.id)
                    .data.userData
                    ?.played,
            )
        }

    @Test
    fun `status pass removes newly unavailable collections and keeps the member tag filter`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin")
            library = library.copy(collectionType = CollectionType.BOXSETS)
            coEvery { mockUserLibraryApi.getItem(libraryId) } returns successResponse(library)
            val first = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET, tags = listOf(CollectionGroups.tag("Sports")))
            val other = first.copy(id = UUID.randomUUID(), tags = listOf(CollectionGroups.tag("Studios")))
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(itemsRequest)) } returnsMany
                listOf(successQueryResult(listOf(first, other)), successQueryResult(listOf(other)))
            val viewModel = createViewModel(GetItemsFilter(tags = listOf("member filter")))
            advanceUntilIdle()
            assertEquals(listOf("member filter"), itemsRequest.captured.tags)
            assertEquals(listOf("Studios"), viewModel.state.value.collectionGroups)
            assertEquals(
                other.id,
                viewModel.state.value.items.successValue
                    ?.single()
                    ?.id,
            )
        }

    /** Kid content rules (review round 6): a kid session never shows collections from before a failed refresh */
    @Test
    fun `a kid session shows no stale collections after a failed refresh and a group pick`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin" && BuildConfig.KID_PROFILES_ENABLED)
            val kid =
                JellyfinUser(
                    1,
                    UUID.randomUUID(),
                    "kid",
                    UUID.randomUUID(),
                    "kid-token",
                    policyState = PolicyState.KID,
                    maxParentalRating = 10,
                )
            every { mockServerRepository.currentUser } returns kid
            library = library.copy(collectionType = CollectionType.BOXSETS)
            coEvery { mockUserLibraryApi.getItem(libraryId) } returns successResponse(library)
            val inGroup =
                BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET, name = "In G", tags = listOf(CollectionGroups.tag("G")))
            val other = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET, name = "Other")
            val requests = mutableListOf<GetItemsRequest>()
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(requests)) } returns successQueryResult(listOf(inGroup, other))
            val viewModel = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertTrue(ItemFields.CAN_DELETE in requests.first().fields.orEmpty())
            assertNull(requests.first().imageTypeLimit)
            assertTrue(viewModel.state.value.items is com.github.damontecres.wholphin.util.DataLoadingState.Success)

            // The server can't be reached any more: picking a group fetches fresh, fails, and shows the error
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } throws IllegalStateException("offline")
            viewModel.onCollectionGroupChange("G")
            advanceUntilIdle()
            assertTrue(viewModel.state.value.items is com.github.damontecres.wholphin.util.DataLoadingState.Error)

            // Another group pick: still nothing from before, never the earlier list
            viewModel.onCollectionGroupChange(null)
            advanceUntilIdle()
            assertTrue(viewModel.state.value.items is com.github.damontecres.wholphin.util.DataLoadingState.Error)
        }

    /** Review round 7: an adult keeps the saved Collections list as before, eg while the server can't be reached */
    @Test
    fun `an adult reopening Collections gets the saved list`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin")
            val adult = JellyfinUser(2, UUID.randomUUID(), "adult", UUID.randomUUID(), "adult-token", policyState = PolicyState.ADULT)
            every { mockServerRepository.currentUser } returns adult
            library = library.copy(collectionType = CollectionType.BOXSETS)
            coEvery { mockUserLibraryApi.getItem(libraryId) } returns successResponse(library)
            val saved = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET, name = "Saved")
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } returns successQueryResult(listOf(saved))
            createViewModel(GetItemsFilter())
            advanceUntilIdle()
            verify(exactly = 0) { toast.show() }

            // Something was watched since, so the remembered list is checked
            HomeFreshness.changed()
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } throws IllegalStateException("offline")
            val reopened = createViewModel(GetItemsFilter())
            advanceUntilIdle()
            val items = reopened.state.value.items
            assertTrue(items is com.github.damontecres.wholphin.util.DataLoadingState.Success)
            // The saved list may be old, so the viewer is told
            verify(exactly = 1) { toast.show() }
        }

    /** The Movies page's tab of [kind], as the page opens it */
    private fun moviesTab(kind: BaseItemKind): CollectionFolderViewModel {
        val adult = JellyfinUser(9, UUID.randomUUID(), "adult", UUID.randomUUID(), "adult-token", policyState = PolicyState.ADULT)
        every { mockServerRepository.currentUser } returns adult
        library = library.copy(collectionType = CollectionType.MOVIES, name = "Movies")
        coEvery { mockUserLibraryApi.getItem(libraryId) } returns successResponse(library)
        return createViewModel(
            filter = GetItemsFilter(includeItemTypes = listOf(kind)),
            recursive = true,
            defaultViewOptions = ViewOptionsPoster,
        )
    }

    @Test
    fun `a kept Library tab picks up changes in the list it is showing`() =
        runTest(testDispatcher) {
            val movie = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.MOVIE, name = "Before")
            var served = movie
            val calls = mutableListOf<GetItemsRequest>()
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(calls)) } coAnswers { successQueryResult(listOf(served)) }
            val vm = moviesTab(BaseItemKind.MOVIE)
            advanceUntilIdle()
            val list = requireNotNull(vm.state.value.items.successValue)
            assertEquals("Before", list.single()?.name)

            // Moments later, with nothing changed on this TV: no request
            calls.clear()
            vm.refreshIfStale()
            advanceUntilIdle()
            assertTrue(calls.isEmpty())

            // Watched on another device
            served = movie.copy(userData = watched(movie.id))
            vm.refreshIfStale(System.nanoTime() + TimeUnit.SECONDS.toNanos(31))
            assertTrue(vm.state.value.items is DataLoadingState.Success)
            advanceUntilIdle()
            assertEquals(1, calls.size)
            assertSame(list, vm.state.value.items.successValue)
            assertTrue(list.single()?.played == true)

            // Changed on this TV: at once, whatever the age
            served = movie.copy(name = "After")
            HomeFreshness.changed()
            assertTrue(vm.canKeepTab())
            vm.refreshIfStale()
            advanceUntilIdle()
            assertEquals("After", list.single()?.name)

            // A failed check leaves the cards, and the next showing tries again
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } throws IllegalStateException("offline")
            HomeFreshness.changed()
            vm.refreshIfStale()
            advanceUntilIdle()
            assertSame(list, vm.state.value.items.successValue)
            served = movie.copy(name = "Again")
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } coAnswers { successQueryResult(listOf(served)) }
            vm.refreshIfStale()
            advanceUntilIdle()
            assertEquals("Again", list.single()?.name)
        }

    @Test
    fun `a kept Library tab the member lost access to stops showing its titles`() =
        runTest(testDispatcher) {
            val movie = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.MOVIE)
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } returns successQueryResult(listOf(movie))
            val vm = moviesTab(BaseItemKind.MOVIE)
            advanceUntilIdle()
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } throws InvalidStatusException(403)
            HomeFreshness.changed()
            vm.refreshIfStale()
            advanceUntilIdle()
            assertTrue(vm.state.value.items is DataLoadingState.Error)
        }

    @Test
    fun `a kept Collections tab picks up newer marks even for a card edited here`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin")
            val card = boxIn("Sports")
            // Not a favourite, on this and every later reply
            val marks = watched(card.id)
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } coAnswers {
                successQueryResult(listOf(card.copy(userData = marks.takeIf { secondArg<GetItemsRequest>().enableUserData != false })))
            }
            val vm = moviesTab(BaseItemKind.BOX_SET)
            advanceUntilIdle()
            coEvery { mockUserLibraryApi.getItem(card.id) } returns
                successResponse(card.copy(userData = marks.copy(isFavorite = true)))
            vm.setFavorite(0, card.id, true)
            advanceUntilIdle()

            fun favorite() =
                vm.state.value.items.successValue
                    ?.single()
                    ?.data
                    ?.userData
                    ?.isFavorite
            assertEquals(true, favorite())

            // Taken off the favourites on another device. The whole list is asked for again after five minutes
            vm.refreshIfStale(System.nanoTime() + TimeUnit.MINUTES.toNanos(4))
            advanceUntilIdle()
            assertEquals(true, favorite())
            vm.refreshIfStale(System.nanoTime() + TimeUnit.SECONDS.toNanos(301))
            assertTrue(vm.state.value.items is DataLoadingState.Success)
            advanceUntilIdle()
            assertEquals(false, favorite())
        }

    private fun watched(id: UUID) =
        UserItemDataDto(
            playbackPositionTicks = 0,
            playCount = 1,
            isFavorite = false,
            played = true,
            key = "fixture",
            itemId = id,
        )

    private fun adultWithCollectionsInDrawer(): JellyfinUser {
        val adult = JellyfinUser(3, UUID.randomUUID(), "adult", UUID.randomUUID(), "adult-token", policyState = PolicyState.ADULT)
        every { mockServerRepository.currentUser } returns adult
        drawer.value =
            NavDrawerItemState(
                allLibraries = listOf(Library(libraryId, "Collections", BaseItemKind.COLLECTION_FOLDER, CollectionType.BOXSETS)),
            )
        return adult
    }

    private fun menuLibrary(): JellyfinUser {
        Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin" && PerfFeatures.collections && PerfFeatures.navigation)
        val user = adultWithCollectionsInDrawer()
        val dto =
            mockk<UserDto> {
                every { id } returns user.id
                every { policy } returns null
            }
        every { mockServerRepository.currentUserDto } returns dto
        every { mockServerRepository.currentServer } returns JellyfinServer(user.serverId, "server", "https://example.org", null)
        library = library.copy(collectionType = CollectionType.BOXSETS)
        coEvery { mockUserLibraryApi.getItem(libraryId) } returns successResponse(library)
        return user
    }

    private fun eligibleFolder(allFolders: Boolean = true): JellyfinUser {
        Assume.assumeTrue(PerfFeatures.firstGroup)
        val user = menuLibrary()
        val access =
            mockk<UserPolicy> {
                every { isDisabled } returns false
                every { maxParentalRating } returns null
                every { enableAllFolders } returns allFolders
            }
        val dto =
            mockk<UserDto> {
                every { id } returns user.id
                every { policy } returns access
            }
        every { mockServerRepository.currentUserDto } returns dto
        return user
    }

    private fun boxIn(group: String) =
        BaseItemDto(
            id = UUID.randomUUID(),
            type = BaseItemKind.BOX_SET,
            name = "Box",
            tags = listOf(CollectionGroups.tag(group)),
        )

    @Test
    fun `only titles with the correct first group appear early and the full grid keeps those objects`() =
        runTest(testDispatcher) {
            val user = eligibleFolder()
            val name = CollectionGroups.firstGroup
            val first = boxIn(name)
            val other = boxIn("Sports").copy(tags = listOf(CollectionGroups.tag("Sports"), CollectionGroups.tag(name)))
            val differentCase = boxIn(name.lowercase())
            val full = CompletableDeferred<Unit>()
            val calls = mutableListOf<GetItemsRequest>()
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(calls)) } coAnswers {
                val request = secondArg<GetItemsRequest>()
                if (request.tags.isNullOrEmpty()) full.await()
                successQueryResult(listOf(other, first, differentCase))
            }
            val vm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertEquals(2, calls.size)
            val whole = calls.single { it.tags.isNullOrEmpty() }
            val subset = calls.single { !it.tags.isNullOrEmpty() }
            assertEquals(user.id, whole.userId)
            assertEquals(libraryId, whole.parentId)
            assertEquals(whole.copy(tags = listOf(CollectionGroups.tag(name))), subset)
            val partial = vm.state.value
            assertTrue(partial.openingGroup)
            assertTrue(partial.collectionGroups.isEmpty())
            assertNull(vm.menuState())
            assertNull(vm.positionOfLetter('B'))
            val opening = requireNotNull(partial.items.successValue?.single())
            assertEquals(first.id, opening.id)
            vm.onCollectionGroupChange("Sports")
            assertSame(partial, vm.state.value)

            full.complete(Unit)
            advanceUntilIdle()
            val complete = requireNotNull(vm.menuState())
            assertFalse(complete.openingGroup)
            assertEquals(listOf(name, "Sports", name.lowercase()), complete.collectionGroups)
            assertEquals(listOf(first.id, other.id, differentCase.id), complete.items.successValue?.map { it?.id })
            assertSame(opening, complete.items.successValue?.first())
            assertEquals(0, vm.positionOfLetter('B'))
            assertEquals(3, calls.size)
            assertEquals(false, calls.last().enableImages)
        }

    @Test
    fun `a late group or unsupported response cannot replace any full list`() =
        runTest(testDispatcher) {
            eligibleFolder()
            val first = boxIn(CollectionGroups.firstGroup)
            val full = CompletableDeferred<Unit>()
            val delayed = CompletableDeferred<Unit>()
            var cancelled = false
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } coAnswers {
                if (secondArg<GetItemsRequest>().tags.isNullOrEmpty()) {
                    full.await()
                    successQueryResult(listOf(first))
                } else {
                    try {
                        delayed.await()
                        successQueryResult(listOf(library))
                    } finally {
                        cancelled = true
                    }
                }
            }
            val vm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertNull(vm.state.value.items.successValue)
            full.complete(Unit)
            advanceUntilIdle()
            assertTrue(cancelled)
            assertFalse(vm.state.value.openingGroup)
            assertEquals(
                first.id,
                vm.state.value.items.successValue
                    ?.single()
                    ?.id,
            )
        }

    @Test
    fun `an unavailable optional group never replaces the normal authenticated folder result`() =
        runTest(testDispatcher) {
            val first = boxIn(CollectionGroups.firstGroup)
            for (code in listOf(400, 403, 404, 429)) {
                eligibleFolder()
                val calls = mutableListOf<GetItemsRequest>()
                val full = CompletableDeferred<Unit>()
                coEvery { GetItemsRequestHandler.execute(mockApi, capture(calls)) } coAnswers {
                    if (!secondArg<GetItemsRequest>().tags.isNullOrEmpty()) throw InvalidStatusException(code)
                    full.await()
                    successQueryResult(listOf(first))
                }
                val vm = createViewModel(GetItemsFilter(), recursive = false)
                advanceUntilIdle()
                assertNull(vm.state.value.items.successValue)
                assertFalse(vm.state.value.openingGroup)
                full.complete(Unit)
                advanceUntilIdle()
                assertEquals(
                    first.id,
                    vm.state.value.items.successValue
                        ?.single()
                        ?.id,
                )
                assertEquals(1, calls.count { !it.tags.isNullOrEmpty() })
                assertEquals(3, calls.size)
                epoch.value++
                mockServerRepository.currentServer?.id?.let(savedCollectionsStore::purgeServer)
                calls.clear()
                createViewModel(GetItemsFilter(), recursive = false)
                advanceUntilIdle()
                assertEquals(if (code == 400 || code == 404) 0 else 1, calls.count { !it.tags.isNullOrEmpty() })
                epoch.value++
                mockServerRepository.currentServer?.id?.let(savedCollectionsStore::purgeServer)
            }
        }

    @Test
    fun `returning library roots for the tag hides the preview and retires it on this server`() =
        runTest(testDispatcher) {
            eligibleFolder()
            val calls = mutableListOf<GetItemsRequest>()
            val first = boxIn(CollectionGroups.firstGroup)
            val full = CompletableDeferred<Unit>()
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(calls)) } coAnswers {
                if (secondArg<GetItemsRequest>().tags.isNullOrEmpty()) {
                    full.await()
                    successQueryResult(listOf(first))
                } else {
                    successQueryResult(listOf(library))
                }
            }
            val vm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertNull(vm.state.value.items.successValue)
            full.complete(Unit)
            advanceUntilIdle()
            assertEquals(
                first.id,
                vm.state.value.items.successValue
                    ?.single()
                    ?.id,
            )
            assertEquals(3, calls.size)
            epoch.value++
            calls.clear()
            createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertEquals(2, calls.size)
            assertTrue(calls.all { it.tags.isNullOrEmpty() })
        }

    @Test
    fun `restoring a position or collection always waits for the full list`() =
        runTest(testDispatcher) {
            eligibleFolder()
            val calls = mutableListOf<GetItemsRequest>()
            val first = boxIn(CollectionGroups.firstGroup)
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(calls)) } returns successQueryResult(listOf(first))
            for (saved in listOf(SavedStateHandle(mapOf("position" to 8)), SavedStateHandle(mapOf("collectionId" to first.id)))) {
                epoch.value++
                calls.clear()
                createViewModel(GetItemsFilter(), recursive = false, savedState = saved)
                advanceUntilIdle()
                assertEquals(2, calls.size)
                assertTrue(calls.all { it.tags.isNullOrEmpty() })
            }
        }

    @Test
    fun `a new session removes already visible opening cards before the full reply arrives`() =
        runTest(testDispatcher) {
            eligibleFolder()
            val first = boxIn(CollectionGroups.firstGroup)
            val full = CompletableDeferred<Unit>()
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } coAnswers {
                if (secondArg<GetItemsRequest>().tags.isNullOrEmpty()) full.await()
                successQueryResult(listOf(first))
            }
            val vm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertTrue(vm.state.value.openingGroup)
            epoch.value++
            advanceUntilIdle()
            assertFalse(vm.state.value.openingGroup)
            assertNull(vm.state.value.items.successValue)
            full.complete(Unit)
            advanceUntilIdle()
            assertNull(vm.state.value.items.successValue)
            assertNull(vm.menuState())
        }

    @Test
    fun `editing a favorite on the first group survives the list and older status replies`() =
        runTest(testDispatcher) {
            eligibleFolder()
            val first = boxIn(CollectionGroups.firstGroup)
            val status =
                UserItemDataDto(
                    playbackPositionTicks = 0,
                    playCount = 0,
                    isFavorite = true,
                    played = false,
                    key = "fixture",
                    itemId = first.id,
                )
            coEvery { mockUserLibraryApi.getItem(first.id) } returns successResponse(first.copy(userData = status))
            val full = CompletableDeferred<Unit>()
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } coAnswers {
                if (secondArg<GetItemsRequest>().tags.isNullOrEmpty()) full.await()
                successQueryResult(listOf(first))
            }
            val vm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertTrue(vm.state.value.openingGroup)
            vm.setFavorite(0, first.id, true)
            advanceUntilIdle()
            assertEquals(
                status,
                vm.state.value.items.successValue
                    ?.single()
                    ?.data
                    ?.userData,
            )
            full.complete(Unit)
            advanceUntilIdle()
            assertFalse(vm.state.value.openingGroup)
            assertEquals(
                status,
                vm.state.value.items.successValue
                    ?.single()
                    ?.data
                    ?.userData,
            )
        }

    @Test
    fun `changing the filter discards an incomplete group and never publishes the old full reply`() =
        runTest(testDispatcher) {
            eligibleFolder()
            val initial = boxIn(CollectionGroups.firstGroup)
            val replacement = boxIn("Sports")
            val full = CompletableDeferred<Unit>()
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } coAnswers {
                val request = secondArg<GetItemsRequest>()
                if (request.tags.isNullOrEmpty()) full.await()
                val row = if (request.tags == listOf("member")) replacement else initial
                successQueryResult(listOf(row))
            }
            val vm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertTrue(vm.state.value.openingGroup)
            vm.onFilterChange(GetItemsFilter(tags = listOf("member")), recursive = false)
            advanceUntilIdle()
            assertFalse(vm.state.value.openingGroup)
            assertEquals(
                replacement.id,
                vm.state.value.items.successValue
                    ?.single()
                    ?.id,
            )
            full.complete(Unit)
            advanceUntilIdle()
            assertEquals(
                replacement.id,
                vm.state.value.items.successValue
                    ?.single()
                    ?.id,
            )
        }

    @Test
    fun `a group a filter leaves empty comes back when the filter is cleared`() =
        runTest(testDispatcher) {
            eligibleFolder()
            val sports = boxIn("Sports")
            val other = boxIn(CollectionGroups.firstGroup)
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } coAnswers {
                val request = secondArg<GetItemsRequest>()
                val wanted = request.ids
                val tags = request.tags
                successQueryResult(
                    listOf(other, sports).filter { box ->
                        (request.isFavorite != true || box == other) && (wanted == null || box.id in wanted) &&
                            (tags.isNullOrEmpty() || box.tags.orEmpty().any { it in tags })
                    },
                )
            }
            val vm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()

            fun shown() =
                vm.state.value.items.successValue
                    ?.map { it?.id }
            vm.onCollectionGroupChange("Sports")
            advanceUntilIdle()
            assertEquals(listOf(sports.id), shown())

            vm.onFilterChange(GetItemsFilter(favorite = true), recursive = false)
            advanceUntilIdle()
            assertNull(vm.state.value.collectionGroup)
            assertEquals(listOf(other.id), shown())
            vm.onFilterChange(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertEquals("Sports", vm.state.value.collectionGroup)
            assertEquals(listOf(sports.id), shown())

            // Choosing ALL under the filter is a choice of its own
            vm.onFilterChange(GetItemsFilter(favorite = true), recursive = false)
            advanceUntilIdle()
            vm.onCollectionGroupChange(null)
            vm.onFilterChange(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertNull(vm.state.value.collectionGroup)
            assertEquals(2, shown()?.size)
        }

    @Test
    fun `a failed full listing retires the first group without caching it`() =
        runTest(testDispatcher) {
            eligibleFolder()
            val first = boxIn(CollectionGroups.firstGroup)
            val full = CompletableDeferred<Unit>()
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } coAnswers {
                if (secondArg<GetItemsRequest>().tags.isNullOrEmpty()) {
                    full.await()
                    error("unavailable")
                }
                successQueryResult(listOf(first))
            }
            val vm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertTrue(vm.state.value.openingGroup)
            full.complete(Unit)
            advanceUntilIdle()
            assertFalse(vm.state.value.openingGroup)
            assertTrue(vm.state.value.items is DataLoadingState.Error)
            assertNull(vm.menuState())
            val next = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertTrue(next.state.value.items is DataLoadingState.Error)
        }

    @Test
    fun `the early group is held for the verified parent and both replies are ignored after a session change`() =
        runTest(testDispatcher) {
            eligibleFolder()
            val first = boxIn(CollectionGroups.firstGroup)
            val details = CompletableDeferred<Unit>()
            val reply = CompletableDeferred<Unit>()
            val calls = mutableListOf<GetItemsRequest>()
            coEvery { mockUserLibraryApi.getItem(libraryId) } coAnswers {
                details.await()
                successResponse(library)
            }
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(calls)) } coAnswers {
                reply.await()
                successQueryResult(listOf(first))
            }
            val vm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertEquals(2, calls.size)
            assertEquals(listOf(CollectionGroups.tag(CollectionGroups.firstGroup)), calls.single { !it.tags.isNullOrEmpty() }.tags)
            assertEquals(false, calls.single { it.tags.isNullOrEmpty() }.enableUserData)
            assertNull(vm.state.value.items.successValue)
            details.complete(Unit)
            advanceUntilIdle()
            assertEquals(2, calls.size)
            epoch.value++
            reply.complete(Unit)
            advanceUntilIdle()
            assertFalse(vm.state.value.openingGroup)
            assertNull(vm.state.value.items.successValue)
            assertNull(vm.menuState())
        }

    @Test
    fun `an explicit filter or a folder absent from the limited member's library list skips the group`() =
        runTest(testDispatcher) {
            val first = boxIn(CollectionGroups.firstGroup)
            val calls = mutableListOf<GetItemsRequest>()
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(calls)) } returns successQueryResult(listOf(first))
            eligibleFolder()
            createViewModel(GetItemsFilter(tags = listOf("member")), recursive = false)
            advanceUntilIdle()
            assertEquals(2, calls.size)
            assertTrue(calls.all { it.tags == listOf("member") })
            calls.clear()
            epoch.value++
            eligibleFolder(allFolders = false)
            drawer.value = NavDrawerItemState()
            createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertEquals(2, calls.size)
            assertTrue(calls.all { it.tags.isNullOrEmpty() })
        }

    @Test
    fun `an adult with selected libraries can open the group from that same listed folder`() =
        runTest(testDispatcher) {
            val user = eligibleFolder(allFolders = false)
            val first = boxIn(CollectionGroups.firstGroup)
            val other = boxIn("Sports")
            val full = CompletableDeferred<Unit>()
            val calls = mutableListOf<GetItemsRequest>()
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(calls)) } coAnswers {
                if (secondArg<GetItemsRequest>().tags.isNullOrEmpty()) {
                    full.await()
                    successQueryResult(listOf(first, other))
                } else {
                    successQueryResult(listOf(first))
                }
            }
            val vm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertTrue(vm.state.value.openingGroup)
            assertEquals(
                first.id,
                vm.state.value.items.successValue
                    ?.single()
                    ?.id,
            )
            val whole = calls.single { it.tags.isNullOrEmpty() }
            assertEquals(user.id, whole.userId)
            assertEquals(libraryId, whole.parentId)
            assertEquals(
                whole.copy(tags = listOf(CollectionGroups.tag(CollectionGroups.firstGroup))),
                calls.single { !it.tags.isNullOrEmpty() },
            )
            full.complete(Unit)
            advanceUntilIdle()
            assertFalse(vm.state.value.openingGroup)
            assertEquals(
                listOf(first.id, other.id),
                vm.state.value.items.successValue
                    ?.map { it?.id },
            )
        }

    @Test
    fun `a folder removed from a limited member's libraries while the tagged read runs cannot paint early`() =
        runTest(testDispatcher) {
            eligibleFolder(allFolders = false)
            val first = boxIn(CollectionGroups.firstGroup)
            val group = CompletableDeferred<Unit>()
            val full = CompletableDeferred<Unit>()
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } coAnswers {
                val request = secondArg<GetItemsRequest>()
                if (request.tags.isNullOrEmpty()) full.await() else group.await()
                successQueryResult(listOf(first))
            }
            val vm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            drawer.value = NavDrawerItemState()
            group.complete(Unit)
            advanceUntilIdle()
            assertFalse(vm.state.value.openingGroup)
            assertNull(vm.state.value.items.successValue)
            full.complete(Unit)
            advanceUntilIdle()
            assertEquals(
                first.id,
                vm.state.value.items.successValue
                    ?.single()
                    ?.id,
            )
        }

    @Test
    fun `a changed first group is replaced and subsequent opens skip the incompatible tag query`() =
        runTest(testDispatcher) {
            eligibleFolder()
            val first = boxIn(CollectionGroups.firstGroup)
            val other = boxIn(CollectionGroups.firstGroup)
            val full = CompletableDeferred<Unit>()
            val calls = mutableListOf<GetItemsRequest>()
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(calls)) } coAnswers {
                if (!secondArg<GetItemsRequest>().tags.isNullOrEmpty()) {
                    successQueryResult(listOf(first))
                } else {
                    full.await()
                    successQueryResult(listOf(other, first))
                }
            }
            val vm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertTrue(vm.state.value.openingGroup)
            vm.position = 0
            full.complete(Unit)
            advanceUntilIdle()
            assertEquals(
                listOf(other.id, first.id),
                vm.state.value.items.successValue
                    ?.map { it?.id },
            )
            assertEquals(1, vm.position)
            calls.clear()
            epoch.value++
            createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertEquals(2, calls.size)
            assertTrue(calls.all { it.tags.isNullOrEmpty() })
        }

    @Test
    fun `rapid drawer returns share the approved list and a single delayed status pass`() =
        runTest(testDispatcher) {
            menuLibrary()
            val card = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET)
            val status = CompletableDeferred<Unit>()
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } coAnswers {
                if (secondArg<GetItemsRequest>().enableUserData == false) {
                    successQueryResult(listOf(card))
                } else {
                    status.await()
                    successQueryResult(listOf(card.copy(childCount = 7, userData = watched(card.id))))
                }
            }
            val vm = createViewModel(GetItemsFilter())
            assertNull(vm.menuState())
            advanceUntilIdle()
            val displayed = vm.state.value
            repeat(3) {
                assertSame(displayed, vm.menuState())
                vm.release()
                assertSame(displayed, vm.menuState())
                vm.onResumePage()
                advanceUntilIdle()
            }
            status.complete(Unit)
            advanceUntilIdle()
            val counted = requireNotNull(vm.menuState()).items.successValue?.single()
            assertEquals(7, counted?.data?.childCount)
            assertEquals(true, counted?.data?.userData?.played)
            coVerify(exactly = 2) { GetItemsRequestHandler.execute(mockApi, any()) }
        }

    @Test
    fun `an interrupted status pass or a fallback list never suppresses the next refresh`() =
        runTest(testDispatcher) {
            menuLibrary()
            val card = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET)
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } coAnswers {
                if (secondArg<GetItemsRequest>().enableUserData != false) error("offline")
                successQueryResult(listOf(card))
            }
            val missed = createViewModel(GetItemsFilter())
            advanceUntilIdle()
            assertEquals(
                card.id,
                missed.state.value.items.successValue
                    ?.single()
                    ?.id,
            )
            assertNull(missed.menuState())

            val refresh = CompletableDeferred<Unit>()
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } coAnswers {
                refresh.await()
                successQueryResult(listOf(card.copy(childCount = 4)))
            }
            val retry = createViewModel(GetItemsFilter())
            advanceUntilIdle()
            assertEquals(
                card.id,
                retry.state.value.items.successValue
                    ?.single()
                    ?.id,
            )
            assertNull(retry.menuState())
            refresh.complete(Unit)
            advanceUntilIdle()
            assertEquals(
                4,
                requireNotNull(retry.menuState())
                    .items.successValue
                    ?.single()
                    ?.data
                    ?.childCount,
            )
        }

    @Test
    fun `a retained direct grid preserves unchanged cards through both passes and loses revoked permissions`() =
        runTest(testDispatcher) {
            menuLibrary()
            val card = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET)
            var reads = 0
            val counts = CompletableDeferred<Unit>()
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } coAnswers {
                reads++
                val row =
                    if (secondArg<GetItemsRequest>().enableUserData == false) {
                        card
                    } else {
                        if (reads == 4) counts.await()
                        card.copy(childCount = 6, canDelete = reads <= 4)
                    }
                successQueryResult(listOf(row))
            }
            val vm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            val original = requireNotNull(requireNotNull(vm.menuState()).items.successValue)
            assertTrue(requireNotNull(original.single()).canDelete)
            val now = System.nanoTime()
            vm.refreshOnDrawerReturn(now + 31_000_000_000L)
            advanceUntilIdle()
            assertEquals(4, reads)
            assertSame(original, requireNotNull(vm.menuState()).items.successValue)
            counts.complete(Unit)
            advanceUntilIdle()
            assertSame(original, requireNotNull(vm.menuState()).items.successValue)
            vm.refreshOnDrawerReturn(now + 62_000_000_000L)
            advanceUntilIdle()
            assertEquals(6, reads)
            assertEquals(
                false,
                requireNotNull(vm.menuState())
                    .items.successValue
                    ?.single()
                    ?.canDelete,
            )
        }

    @Test
    fun `return after thirty seconds keeps the current grid and joins one live refresh`() =
        runTest(testDispatcher) {
            menuLibrary()
            val first = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET)
            val next = first.copy(id = UUID.randomUUID())
            val delayed = CompletableDeferred<Unit>()
            var reads = 0
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } coAnswers {
                reads++
                if (reads == 3) delayed.await()
                successQueryResult(listOf(if (reads <= 2) first else next))
            }
            val vm = createViewModel(GetItemsFilter())
            advanceUntilIdle()
            val firstPage = requireNotNull(vm.menuState())
            val now = System.nanoTime()
            vm.refreshOnDrawerReturn(now)
            advanceUntilIdle()
            assertEquals(2, reads)
            vm.refreshOnDrawerReturn(now + 31_000_000_000L)
            runCurrent()
            assertSame(firstPage, vm.menuState(now + 31_000_000_000L))
            assertEquals(3, reads)
            vm.refreshOnDrawerReturn(now + 63_000_000_000L)
            runCurrent()
            assertEquals(3, reads)
            delayed.complete(Unit)
            advanceUntilIdle()
            assertEquals(4, reads)
            assertEquals(
                next.id,
                vm
                    .menuState(now + 65_000_000_000L)
                    ?.items
                    ?.successValue
                    ?.single()
                    ?.id,
            )
            // Successful refreshOnDrawerReturn at +31s extends verifiedAt, eliminating the 90s cliff.
            assertNotNull(vm.menuState(now + 91_000_000_000L))
            // Still expires 90s after the last successful verification (+31s + 91s = +122s).
            assertNull(vm.menuState(now + 122_000_000_000L))
        }

    @Test
    fun `drawer approval expires and never crosses edits profiles filters or groups`() =
        runTest(testDispatcher) {
            val user = menuLibrary()
            val card = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET, tags = listOf(CollectionGroups.tag("Sports")))
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } returns successQueryResult(listOf(card))
            val vm = createViewModel(GetItemsFilter())
            advanceUntilIdle()
            assertSame(vm.state.value, vm.menuState())
            assertNull(vm.menuState(System.nanoTime() + 91_000_000_000L))
            every { mockServerRepository.currentUser } returns user.copy(accessToken = "changed")
            assertNull(vm.menuState())
            every { mockServerRepository.currentUser } returns user.copy(policyState = PolicyState.KID)
            assertNull(vm.menuState())
            every { mockServerRepository.currentUser } returns user
            assertSame(vm.state.value, vm.menuState())
            HomeFreshness.changed()
            assertNull(vm.menuState())

            val page = createViewModel(GetItemsFilter())
            advanceUntilIdle()
            assertSame(page.state.value, page.menuState())
            page.onCollectionGroupChange("Sports")
            assertNull(page.menuState())
            val filtered = createViewModel(GetItemsFilter(tags = listOf("member filter")))
            advanceUntilIdle()
            assertNull(filtered.menuState())
            val editing = createViewModel(GetItemsFilter())
            advanceUntilIdle()
            assertSame(editing.state.value, editing.menuState())
            editing.onFilterChange(GetItemsFilter(favorite = true), recursive = true)
            assertNull(editing.menuState()) // before debounce
            advanceUntilIdle()
            assertNull(editing.menuState())
            val reopened = createViewModel(GetItemsFilter())
            advanceUntilIdle()
            assertSame(reopened.state.value, reopened.menuState())
            epoch.value++
            assertNull(reopened.menuState())
        }

    /** A title count makes Jellyfin check every collection's members, so the posters no longer wait for it. */
    @Test
    fun `the first Collections query leaves title counts to the status pass`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin" && PerfFeatures.collections)
            library = library.copy(collectionType = CollectionType.BOXSETS)
            coEvery { mockUserLibraryApi.getItem(libraryId) } returns successResponse(library)
            val sports =
                BaseItemDto(
                    id = UUID.randomUUID(),
                    type = BaseItemKind.BOX_SET,
                    name = "Sports",
                    tags = listOf(CollectionGroups.tag("Sports")),
                )
            val requests = mutableListOf<GetItemsRequest>()
            val status = CompletableDeferred<Unit>()
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(requests)) } coAnswers {
                if (secondArg<GetItemsRequest>().enableUserData == false) {
                    successQueryResult(listOf(sports))
                } else {
                    status.await()
                    successQueryResult(listOf(sports.copy(childCount = 12, userData = watched(sports.id))))
                }
            }
            val vm = createViewModel(GetItemsFilter())
            advanceUntilIdle()
            // The posters and groups show before the counts
            assertEquals(
                null,
                vm.state.value.items.successValue
                    ?.single()
                    ?.data
                    ?.childCount,
            )
            assertEquals(listOf("Sports"), vm.state.value.collectionGroups)
            assertTrue(ItemFields.CHILD_COUNT !in requests.first().fields.orEmpty())
            assertTrue(ItemFields.TAGS in requests.first().fields.orEmpty())

            status.complete(Unit)
            advanceUntilIdle()
            // Still two requests: the status pass brings the counts with the marks
            assertEquals(2, requests.size)
            assertEquals(listOf(ItemFields.CHILD_COUNT), requests.last().fields)
            assertEquals(false, requests.last().enableImages)
            val counted =
                vm.state.value.items.successValue
                    ?.single()
            assertEquals(12, counted?.data?.childCount)
            assertEquals(12, counted?.countBadge)
            assertEquals(true, counted?.data?.userData?.played)
        }

    @Test
    fun `direct adult posters use one image per type and merge permission by ID without extra reads`() =
        runTest(testDispatcher) {
            val user = menuLibrary()
            val first =
                BaseItemDto(
                    id = UUID.randomUUID(),
                    type = BaseItemKind.BOX_SET,
                    name = "First",
                    overview = "Details",
                    tags = listOf(CollectionGroups.tag("Sports")),
                )
            val second = first.copy(id = UUID.randomUUID(), name = "Second")
            val pending = CompletableDeferred<Unit>()
            val calls = mutableListOf<GetItemsRequest>()
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(calls)) } coAnswers {
                if (secondArg<GetItemsRequest>().enableUserData == false) {
                    successQueryResult(listOf(first, second))
                } else {
                    pending.await()
                    successQueryResult(
                        listOf(
                            second.copy(childCount = 6, canDelete = true, userData = watched(second.id)),
                            first.copy(childCount = 2, canDelete = false),
                        ),
                    )
                }
            }
            val vm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            val cards =
                requireNotNull(vm.menuState())
                    .items.successValue
                    .orEmpty()
                    .filterNotNull()
            assertEquals(listOf(first.id, second.id), cards.map { it.id })
            assertEquals("Details", cards.first().data.overview)
            assertTrue(cards.none { it.canDelete })
            assertEquals(listOf(ItemFields.TAGS), calls.first().fields)
            assertEquals(1, calls.first().imageTypeLimit)
            assertEquals(listOf(ImageType.PRIMARY), calls.first().enableImageTypes)
            vm.position = 1
            pending.complete(Unit)
            advanceUntilIdle()
            assertEquals(2, calls.size)
            assertTrue(calls.all { it.userId == user.id && it.parentId == libraryId && it.recursive == false })
            assertEquals(listOf(ItemFields.CHILD_COUNT, ItemFields.CAN_DELETE), calls.last().fields)
            assertEquals(false, calls.last().enableImages)
            assertNull(calls.last().imageTypeLimit)
            val updated =
                requireNotNull(vm.menuState())
                    .items.successValue
                    .orEmpty()
                    .filterNotNull()
            assertEquals(listOf(first.id, second.id), updated.map { it.id })
            assertEquals(1, vm.position)
            assertEquals(listOf(false, true), updated.map { it.canDelete })
            assertEquals(listOf(2, 6), updated.map { it.countBadge })
            assertTrue(updated.last().played)
        }

    @Test
    fun `enabling media management cannot reuse a poster without its deletion verdict`() =
        runTest(testDispatcher) {
            menuLibrary()
            val card = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET)
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } returns successQueryResult(listOf(card))
            createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()

            val read = CompletableDeferred<Unit>()
            val requests = mutableListOf<GetItemsRequest>()
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(requests)) } coAnswers {
                if (secondArg<GetItemsRequest>().enableUserData == false) {
                    read.await()
                    successQueryResult(listOf(card.copy(canDelete = true)))
                } else {
                    successQueryResult(listOf(card.copy(childCount = 3)))
                }
            }
            val vm = createViewModel(GetItemsFilter(), recursive = false, manageMedia = true)
            advanceUntilIdle()
            assertNull(vm.state.value.items.successValue)
            assertTrue(ItemFields.CAN_DELETE in requests.single().fields.orEmpty())
            read.complete(Unit)
            advanceUntilIdle()
            assertEquals(2, requests.size)
            assertEquals(listOf(ItemFields.CHILD_COUNT), requests.last().fields)
            assertEquals(
                true,
                vm.state.value.items.successValue
                    ?.single()
                    ?.canDelete,
            )
        }

    @Test
    fun `the Collections query starts with the drawer library while the folder loads, and is sent once`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin" && PerfFeatures.collections)
            val adult = adultWithCollectionsInDrawer()
            library = library.copy(collectionType = CollectionType.BOXSETS, name = "Collections")
            val folder = CompletableDeferred<Unit>()
            coEvery { mockUserLibraryApi.getItem(libraryId) } coAnswers {
                folder.await()
                successResponse(library)
            }
            val one =
                BaseItemDto(
                    id = UUID.randomUUID(),
                    type = BaseItemKind.BOX_SET,
                    name = "One",
                    tags = listOf(CollectionGroups.tag("Studios")),
                )
            val requests = mutableListOf<GetItemsRequest>()
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(requests)) } returns successQueryResult(listOf(one))
            val vm = createViewModel(GetItemsFilter())
            advanceUntilIdle()
            // Adult fast path publishes the drawer library immediately without blocking on getItem(parentId).
            assertEquals(2, requests.size)
            assertEquals(false, requests.first().enableUserData)
            assertEquals(listOf(BaseItemKind.BOX_SET), requests.first().includeItemTypes)
            assertEquals(adult.id, requests.first().userId)
            assertEquals(libraryId, requests.first().parentId)
            assertTrue(vm.state.value.item is DataLoadingState.Success)
            assertEquals(
                one.id,
                vm.state.value.items.successValue
                    ?.single()
                    ?.id,
            )
            // Drawer reuse still waits until getItem(parentId) verifies and populates parents cache.
            assertNull(vm.menuState())

            folder.complete(Unit)
            advanceUntilIdle()
            // Parent confirmation triggers no duplicate query.
            assertEquals(2, requests.size)
            assertTrue(requests.last().enableUserData != false)
            assertEquals(
                one.id,
                vm.state.value.items.successValue
                    ?.single()
                    ?.id,
            )
            assertEquals(listOf("Studios"), vm.state.value.collectionGroups)
        }

    @Test
    fun `a drawer library that disagrees with the folder is cancelled and never shown`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin" && PerfFeatures.collections)
            adultWithCollectionsInDrawer()
            // The server's folder is a music video library
            val folder = CompletableDeferred<Unit>()
            coEvery { mockUserLibraryApi.getItem(libraryId) } coAnswers {
                folder.await()
                successResponse(library)
            }
            var earlyCancelled = false
            val requests = mutableListOf<GetItemsRequest>()
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(requests)) } coAnswers {
                if (secondArg<GetItemsRequest>().includeItemTypes == listOf(BaseItemKind.BOX_SET)) {
                    try {
                        awaitCancellation()
                    } finally {
                        earlyCancelled = true
                    }
                } else {
                    successQueryResult(totalRecordCount = LIBRARY_ITEM_COUNT)
                }
            }
            val vm = createViewModel(GetItemsFilter())
            advanceUntilIdle()
            folder.complete(Unit)
            advanceUntilIdle()
            assertTrue(earlyCancelled)
            assertTrue(vm.state.value.items.successValue is ApiRequestPager<*>)
            assertEquals(1, requests.count { it.includeItemTypes == listOf(BaseItemKind.BOX_SET) })
        }

    @Test
    fun `a profile change while the folder loads cancels the early query and shows nothing`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin" && PerfFeatures.collections)
            adultWithCollectionsInDrawer()
            library = library.copy(collectionType = CollectionType.BOXSETS)
            val folder = CompletableDeferred<Unit>()
            coEvery { mockUserLibraryApi.getItem(libraryId) } coAnswers {
                folder.await()
                successResponse(library)
            }
            var earlyCancelled = false
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } coAnswers {
                try {
                    awaitCancellation()
                } finally {
                    earlyCancelled = true
                }
            }
            val vm = createViewModel(GetItemsFilter())
            advanceUntilIdle()
            coVerify(exactly = 1) { GetItemsRequestHandler.execute(mockApi, any()) }

            epoch.value++
            folder.complete(Unit)
            advanceUntilIdle()
            assertTrue(earlyCancelled)
            assertTrue(vm.state.value.items !is DataLoadingState.Success)
            coVerify(exactly = 1) { GetItemsRequestHandler.execute(mockApi, any()) }
        }

    /**
     * /Persons has no nameLessThan or startIndex, so counting up to a letter is not expressible.
     * Falling back to /Items would count media rather than people, so guard against it even though no
     * screen currently sorts people by name.
     */
    @Test
    fun `positionOfLetter does not fall back to counting items for the PERSON override`() =
        runTest(testDispatcher) {
            val viewModel = createViewModel(GetItemsFilter(override = GetItemsFilterOverride.PERSON))
            advanceUntilIdle()

            val position = viewModel.positionOfLetter('K')

            assertEquals(null, position)
            coVerify(exactly = 0) { GetItemsRequestHandler.execute(any(), any<GetItemsRequest>()) }
        }

    @Test
    fun `positionOfLetter counts items for the NONE override`() =
        runTest(testDispatcher) {
            val viewModel =
                createViewModel(
                    GetItemsFilter(
                        override = GetItemsFilterOverride.NONE,
                        includeItemTypes = listOf(BaseItemKind.MUSIC_VIDEO),
                    ),
                )
            advanceUntilIdle()

            val position = viewModel.positionOfLetter('K')

            assertEquals(LIBRARY_ITEM_COUNT, position)
            assertEquals("K", itemsRequest.captured.nameLessThan)
            assertEquals(libraryId, itemsRequest.captured.parentId)
            assertEquals(1, itemsRequest.captured.limit)
            assertEquals(true, itemsRequest.captured.enableTotalRecordCount)
            assertEquals(false, itemsRequest.captured.enableImages)
            assertEquals(false, itemsRequest.captured.enableUserData)
            assertNull(itemsRequest.captured.fields)
        }

    @Test
    fun `hintedParent fast path fails closed and purges caches when parent getItem returns 403`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin" && PerfFeatures.collections)
            eligibleFolder()
            val card = boxIn("Sports")
            val folder = CompletableDeferred<Unit>()
            coEvery { mockUserLibraryApi.getItem(libraryId) } coAnswers {
                folder.await()
                throw InvalidStatusException(403)
            }
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } returns successQueryResult(listOf(card))
            val vm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertTrue(vm.state.value.items is DataLoadingState.Success)

            folder.complete(Unit)
            advanceUntilIdle()
            assertTrue(vm.state.value.item is DataLoadingState.Error)
            assertTrue(vm.state.value.items is DataLoadingState.Error)
            assertNull(vm.menuState())
        }

    @Test
    fun `showDetails view option retains OVERVIEW and full enableImageTypes`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin" && PerfFeatures.collections)
            menuLibrary()
            val card = boxIn("Sports").copy(overview = "Long description")
            val calls = mutableListOf<GetItemsRequest>()
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(calls)) } returns successQueryResult(listOf(card))
            createViewModel(
                GetItemsFilter(),
                recursive = false,
                defaultViewOptions = ViewOptionsPoster.copy(showDetails = true),
            )
            advanceUntilIdle()
            assertEquals(listOf(ItemFields.TAGS, ItemFields.OVERVIEW), calls.first().fields)
            assertEquals(
                listOf(ImageType.PRIMARY, ImageType.THUMB, ImageType.BACKDROP, ImageType.LOGO),
                calls.first().enableImageTypes,
            )
        }

    @Test
    fun `thumb cards also ask for the backdrop they fall back to`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin" && PerfFeatures.collections)
            menuLibrary()
            val calls = mutableListOf<GetItemsRequest>()
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(calls)) } returns successQueryResult(listOf(boxIn("Sports")))
            createViewModel(
                GetItemsFilter(),
                recursive = false,
                defaultViewOptions = ViewOptionsPoster.copy(imageType = ViewOptionImageType.THUMB),
            )
            advanceUntilIdle()
            assertEquals(listOf(ImageType.THUMB, ImageType.BACKDROP), calls.first().enableImageTypes)
        }

    @Test
    fun `chunked status pass fetches viewport first reuses StreamingServicesCache and chunks remaining IDs`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin" && PerfFeatures.collections)
            val user = eligibleFolder()
            val regular =
                List(70) { i ->
                    BaseItemDto(
                        id = UUID(0, 1000L + i),
                        type = BaseItemKind.BOX_SET,
                        name = "Collection %03d".format(i),
                        tags = listOf(CollectionGroups.tag(if (i < 30) CollectionGroups.firstGroup else "Sports")),
                    )
                }
            val streaming =
                BaseItemDto(
                    id = UUID(0, 2000L),
                    type = BaseItemKind.BOX_SET,
                    name = "Netflix",
                    tags = listOf(CollectionGroups.tag("Streaming Services"), StreamingCollections.TAG),
                )
            val uncachedStreaming =
                BaseItemDto(
                    id = UUID(0, 2001L),
                    type = BaseItemKind.BOX_SET,
                    name = "Hulu",
                    tags = listOf(CollectionGroups.tag("Streaming Services"), StreamingCollections.TAG),
                )
            val allItems = regular + streaming + uncachedStreaming
            val byId = allItems.associateBy { it.id }
            val calls = mutableListOf<GetItemsRequest>()
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(calls)) } coAnswers {
                val req = secondArg<GetItemsRequest>()
                when {
                    req.tags == listOf(StreamingCollections.TAG) -> {
                        successQueryResult(listOf(streaming.copy(childCount = 2299)))
                    }

                    req.tags == listOf(CollectionGroups.tag(CollectionGroups.firstGroup)) -> {
                        successQueryResult(regular.take(30))
                    }

                    !req.ids.isNullOrEmpty() -> {
                        val fields = req.fields.orEmpty()
                        val matching =
                            req.ids!!.mapNotNull { id ->
                                byId[id]?.copy(
                                    childCount =
                                        if (ItemFields.CHILD_COUNT in fields) {
                                            when (id) {
                                                streaming.id -> 2299
                                                uncachedStreaming.id -> 555
                                                else -> 11
                                            }
                                        } else {
                                            null
                                        },
                                    canDelete = if (ItemFields.CAN_DELETE in fields) id == streaming.id else null,
                                    userData = if (req.enableUserData != false) watched(id) else null,
                                )
                            }
                        successQueryResult(matching)
                    }

                    else -> {
                        successQueryResult(allItems)
                    }
                }
            }
            val vm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            val cards = requireNotNull(vm.state.value.items.successValue).filterNotNull()
            assertEquals(72, cards.size)
            assertTrue(
                cards
                    .filter { it.id != streaming.id && it.id != uncachedStreaming.id }
                    .all { it.countBadge == 11 && it.played },
            )
            val netflixCard = cards.single { it.id == streaming.id }
            assertEquals(2299, netflixCard.countBadge)
            assertTrue(netflixCard.canDelete)
            assertTrue(netflixCard.played)
            val huluCard = cards.single { it.id == uncachedStreaming.id }
            assertEquals(555, huluCard.countBadge)
            assertFalse(huluCard.canDelete)
            assertTrue(huluCard.played)
            // Marks of streaming BoxSets are slow for the server: one query, sent when everything else is in.
            val idQueries = calls.filter { !it.ids.isNullOrEmpty() }
            assertTrue(idQueries.isNotEmpty())
            val streamingMarks =
                idQueries.single {
                    (streaming.id in it.ids.orEmpty() || uncachedStreaming.id in it.ids.orEmpty()) &&
                        it.enableUserData != false
                }
            assertSame(calls.last(), streamingMarks)
            assertEquals(setOf(streaming.id, uncachedStreaming.id), streamingMarks.ids.orEmpty().toSet())
            assertNull(streamingMarks.fields)
            // Cached streaming BoxSet only fetches CAN_DELETE (never slow CHILD_COUNT); uncached falls back to both.
            val netflixQuery = idQueries.single { it !== streamingMarks && streaming.id in it.ids.orEmpty() }
            assertEquals(listOf(ItemFields.CAN_DELETE), netflixQuery.fields)
            val huluQuery = idQueries.single { it !== streamingMarks && uncachedStreaming.id in it.ids.orEmpty() }
            assertEquals(listOf(ItemFields.CHILD_COUNT, ItemFields.CAN_DELETE), huluQuery.fields)
            // Viewport top-28 splits into 2×14 micro-batches and remaining regular chunks stay <= 48.
            val regularIdQueries = idQueries.filter { it.enableUserData == true }
            assertEquals(2, regularIdQueries.count { it.ids!!.size == 14 })
            assertTrue(regularIdQueries.all { it.ids!!.size <= 48 })
            // Verify userId matches adult viewer on all chunk queries.
            assertTrue(idQueries.all { it.userId == user.id && it.enableImages == false })
        }

    @Test
    fun `Movies library tab uses hintedParent parallel load pageSize 36 and imageTypeLimit 1`() =
        runTest(testDispatcher) {
            val adult = JellyfinUser(9, UUID.randomUUID(), "adult", UUID.randomUUID(), "adult-token", policyState = PolicyState.ADULT)
            every { mockServerRepository.currentUser } returns adult
            drawer.value =
                NavDrawerItemState(
                    allLibraries = listOf(Library(libraryId, "Movies", BaseItemKind.COLLECTION_FOLDER, CollectionType.MOVIES)),
                )
            library = library.copy(collectionType = CollectionType.MOVIES, name = "Movies")
            val folder = CompletableDeferred<Unit>()
            coEvery { mockUserLibraryApi.getItem(libraryId) } coAnswers {
                folder.await()
                successResponse(library)
            }
            val captured = mutableListOf<GetItemsRequest>()
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(captured)) } returns
                successQueryResult(totalRecordCount = 200)

            val vm =
                createViewModel(
                    filter = GetItemsFilter(includeItemTypes = listOf(BaseItemKind.MOVIE)),
                    recursive = true,
                    defaultViewOptions = ViewOptionsPoster,
                )
            advanceUntilIdle()
            // Started in parallel with getItem(parentId) before folder completed.
            assertTrue(vm.state.value.item is DataLoadingState.Success)
            assertTrue(vm.state.value.items.successValue is ApiRequestPager<*>)
            assertTrue(captured.isNotEmpty())
            assertEquals(36, captured.first().limit)
            assertEquals(1, captured.first().imageTypeLimit)
            folder.complete(Unit)
            advanceUntilIdle()
        }

    @Test
    fun `stampDestination stamps MediaItem for adult session and never stamps kid session`() =
        runTest(testDispatcher) {
            val adult = menuLibrary()
            val adultVm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            val item = BaseItem(boxIn("Sports"))
            val adultDest = Destination.MediaItem(item)
            assertTrue(adultVm.stampDestination(adultDest))
            assertEquals(epoch.value, adultDest.openingEpoch)
            assertEquals(adult.id, adultDest.openingUserId)

            epoch.value++
            val kid =
                JellyfinUser(
                    12,
                    UUID.randomUUID(),
                    "kid",
                    UUID.randomUUID(),
                    "kid-token",
                    policyState = PolicyState.KID,
                    maxParentalRating = 10,
                )
            every { mockServerRepository.currentUser } returns kid
            val kidVm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            val kidDest = Destination.MediaItem(item)
            assertFalse(kidVm.stampDestination(kidDest))
            assertEquals(-1L, kidDest.openingEpoch)
            assertNull(kidDest.openingUserId)
        }

    private fun realUserPolicy(
        isDisabled: Boolean = false,
        maxParentalRating: Int? = null,
        enableAllFolders: Boolean = true,
    ) = UserPolicy(
        isAdministrator = false,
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

    @Test
    fun `adult SavedCollections disk snapshot publishes immediately with SWR skips firstGroup and purges on 403`() =
        runTest(testDispatcher) {
            Assume.assumeTrue(BuildConfig.FLAVOR == "weaselfin" && PerfFeatures.collections)
            val adult = menuLibrary()
            val policy = realUserPolicy(enableAllFolders = true)
            val dto =
                mockk<UserDto> {
                    every { id } returns adult.id
                    every { this@mockk.policy } returns policy
                }
            every { mockServerRepository.currentUserDto } returns dto

            val cachedCard = boxIn(CollectionGroups.firstGroup).copy(name = "Cached Box", childCount = 4)
            val refreshedCard = boxIn("Sports").copy(name = "Fresh Box", childCount = 9)
            val diskIndex =
                CollectionIndex.build(
                    CollectionGroups.buckets(listOf(cachedCard), true),
                    useSeries = false,
                    previous = null,
                )
            savedCollectionsStore.write(
                user = adult,
                folderId = libraryId,
                policy = policy,
                index = diskIndex,
                useSeriesForPrimary = false,
            ) { true }

            val liveRefresh = CompletableDeferred<Unit>()
            val calls = mutableListOf<GetItemsRequest>()
            coEvery { GetItemsRequestHandler.execute(mockApi, capture(calls)) } coAnswers {
                liveRefresh.await()
                successQueryResult(listOf(refreshedCard))
            }
            val vm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()

            // Disk snapshot published immediately with openingGroup=false and NO firstGroup extra query.
            assertFalse(vm.state.value.openingGroup)
            assertEquals(
                listOf(cachedCard.id),
                vm.state.value.items.successValue
                    ?.map { it?.id },
            )
            assertTrue(calls.all { it.tags.isNullOrEmpty() })

            // Background SWR finishes and updates to the live list + persists to disk.
            liveRefresh.complete(Unit)
            advanceUntilIdle()
            assertEquals(
                listOf(refreshedCard.id),
                vm.state.value.items.successValue
                    ?.map { it?.id },
            )

            // A kid profile on the same server never reads the adult's disk snapshot.
            epoch.value++
            val kid = adult.copy(policyState = PolicyState.KID, maxParentalRating = 10)
            val kidPolicy = realUserPolicy(maxParentalRating = 10)
            val kidDto =
                mockk<UserDto> {
                    every { id } returns kid.id
                    every { this@mockk.policy } returns kidPolicy
                }
            every { mockServerRepository.currentUser } returns kid
            every { mockServerRepository.currentUserDto } returns kidDto
            val kidDeferred = CompletableDeferred<Unit>()
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } coAnswers {
                kidDeferred.await()
                successQueryResult(emptyList())
            }
            val kidVm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertNull(kidVm.state.value.items.successValue)
            kidDeferred.complete(Unit)
            advanceUntilIdle()

            // Re-write adult disk snapshot, then verify 403 during SWR fails closed and purges disk + memory.
            epoch.value++
            every { mockServerRepository.currentUser } returns adult
            every { mockServerRepository.currentUserDto } returns dto
            savedCollectionsStore.write(
                user = adult,
                folderId = libraryId,
                policy = policy,
                index = diskIndex,
                useSeriesForPrimary = false,
            ) { true }
            coEvery { GetItemsRequestHandler.execute(mockApi, any()) } throws InvalidStatusException(403)
            val deniedVm = createViewModel(GetItemsFilter(), recursive = false)
            advanceUntilIdle()
            assertTrue(deniedVm.state.value.items is DataLoadingState.Error)
            assertNull(savedCollectionsStore.read(adult, libraryId, policy, useSeriesForPrimary = false))
            assertNull(savedCollectionsStore.getMemory(epoch.value, adult, libraryId, policy, useSeriesForPrimary = false))
        }

    companion object {
        private const val LIBRARY_ITEM_COUNT = 7315
        private const val PERSON_COUNT = 12
    }
}
