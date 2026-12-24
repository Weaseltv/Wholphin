package com.github.damontecres.wholphin.ui.detail

import android.widget.Toast
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModelStore
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.LibraryDisplayInfoDao
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.GetItemsFilter
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.LibraryDisplayInfo
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.services.BackdropService
import com.github.damontecres.wholphin.services.FavoriteWatchManager
import com.github.damontecres.wholphin.services.HomeFreshness
import com.github.damontecres.wholphin.services.KeyValueService
import com.github.damontecres.wholphin.services.LibraryDisplayInfoCache
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.StreamingCollections
import com.github.damontecres.wholphin.services.StreamingQuickList
import com.github.damontecres.wholphin.services.StreamingQuickListService
import com.github.damontecres.wholphin.services.ThemeSongPlayer
import com.github.damontecres.wholphin.ui.AspectRatio
import com.github.damontecres.wholphin.ui.components.ViewOptionImageType
import com.github.damontecres.wholphin.ui.data.SortAndDirection
import com.github.damontecres.wholphin.ui.detail.collection.CollectionDetailsMemory
import com.github.damontecres.wholphin.ui.detail.collection.CollectionViewModel
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.successQueryResult
import com.github.damontecres.wholphin.ui.successResponse
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.api.operations.UserLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.jellyfin.sdk.model.api.UserPolicy
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class StreamingCollectionViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val api = mockk<ApiClient>()
    private val userApi = mockk<UserLibraryApi>()
    private val repository = mockk<ServerRepository>()
    private val epoch = MutableStateFlow(1L)
    private val displayInfo = mockk<LibraryDisplayInfoDao>()
    private lateinit var displayInfoCache: LibraryDisplayInfoCache
    private lateinit var detailsMemory: CollectionDetailsMemory
    private val saved = MutableStateFlow<LibraryDisplayInfo?>(null)
    private val requests = mutableListOf<GetItemsRequest>()
    private val favoriteWatchManager = mockk<FavoriteWatchManager>(relaxed = true)
    private val themeSongPlayer = mockk<ThemeSongPlayer>(relaxed = true)
    private val backdropService = mockk<BackdropService>(relaxed = true)
    private val quickLists = mockk<StreamingQuickListService>(relaxed = true)
    private val nav = mockk<NavigationManager>(relaxed = true)
    private val store = ViewModelStore()
    private var collectionTag = StreamingCollections.TAG
    private var currentSnapshot = true
    private var preferences: Preferences = emptyPreferences()
    private var movieId = UUID.randomUUID()
    private val collectionId = UUID.randomUUID()
    private val user =
        JellyfinUser(rowId = 1, id = UUID.randomUUID(), name = "test member", serverId = UUID.randomUUID(), accessToken = "test-token")

    @Before
    fun setup() {
        assumeTrue(BuildConfig.FLAVOR == "weaselfin")
        WholphinDispatchers.configure(dispatcher)
        displayInfoCache = LibraryDisplayInfoCache(displayInfo, TestScope(dispatcher))
        detailsMemory = CollectionDetailsMemory()
        every { api.userLibraryApi } returns userApi
        every { repository.currentUser } returns user
        every { repository.currentUserDto } returns null
        every { repository.sessionEpoch } returns epoch
        every { nav.backStack } returns mutableListOf()
        every { displayInfo.getItem(any<JellyfinUser>(), any<UUID>()) } answers { saved.value }
        every { displayInfo.getItem(any<Int>(), any<String>()) } answers { saved.value }
        every { repository.currentUserFlow } returns MutableStateFlow(user)
        every { displayInfo.getItemAsFlow(any(), any()) } returns saved
        every { displayInfo.saveItem(any()) } answers {
            saved.value = firstArg()
            1L
        }
        coEvery { userApi.getItem(itemId = collectionId, userId = user.id) } answers {
            successResponse(
                BaseItemDto(id = collectionId, name = "Netflix", type = BaseItemKind.BOX_SET, tags = listOf(collectionTag)),
            )
        }
        mockkObject(GetItemsRequestHandler)
        coEvery { GetItemsRequestHandler.execute(api, any()) } answers {
            requests.add(secondArg())
            successQueryResult(listOf(BaseItemDto(id = movieId, name = "Test movie", type = BaseItemKind.MOVIE)))
        }
    }

    @After
    fun cleanup() {
        displayInfoCache.clear()
        store.clear()
        WholphinDispatchers.reset()
        unmockkObject(GetItemsRequestHandler)
    }

    private fun create(): CollectionViewModel {
        val dataStore = mockk<DataStore<Preferences>>()
        every { dataStore.data } returns MutableStateFlow(preferences)
        return CollectionViewModel(
            context = mockk(relaxed = true),
            api = api,
            serverRepository = repository,
            navigationManager = nav,
            preferencesService = mockk(relaxed = true),
            themeSongPlayer = themeSongPlayer,
            mediaManagementService = mockk(relaxed = true),
            favoriteWatchManager = favoriteWatchManager,
            backdropService = backdropService,
            keyValueService = KeyValueService(dataStore),
            libraryDisplayInfoCache = displayInfoCache,
            imageUrlService = mockk(relaxed = true),
            serverReportService = mockk(relaxed = true),
            filterOptionCache = mockk(relaxed = true),
            quickListService = quickLists,
            justWatchRowService =
                mockk {
                    coEvery { serviceLists(any(), any(), any()) } returns StreamingCollections.justWatch("Netflix")
                },
            collectionDetailsMemory = detailsMemory,
            itemId = collectionId,
        ).also { store.put("collection", it) }
    }

    private fun selectService(): BaseItemDto {
        val service =
            BaseItemDto(id = collectionId, name = "Netflix", type = BaseItemKind.BOX_SET, tags = listOf(collectionTag), childCount = 99)
        every { repository.currentUser } returns user.copy(policyState = PolicyState.ADULT)
        every { nav.backStack } returns mutableListOf(Destination.MediaItem(BaseItem(service, false)))
        every { quickLists.canFilterLocally(any()) } returns true
        every { quickLists.newest(user.id, collectionId, null) } returns
            flowOf(
                StreamingQuickListService.Progress(
                    listOf(BaseItem(BaseItemDto(id = movieId, name = "Test movie", type = BaseItemKind.MOVIE))),
                    complete = true,
                    memberTotal = 1,
                ),
            )
        return service
    }

    @Test
    fun `clicked service checks lightweight parent before publishing titles`() =
        runTest(dispatcher) {
            val service = selectService()
            val release = CompletableDeferred<Unit>()
            coEvery { GetItemsRequestHandler.execute(api, match { it.tags?.contains(StreamingCollections.TAG) == true }) } coAnswers {
                requests.add(secondArg())
                release.await()
                successQueryResult(listOf(service))
            }
            val vm = create()
            advanceUntilIdle()
            assertTrue(
                vm.state.value.items
                    .isEmpty(),
            )
            assertNull(
                vm.state.value.collection
                    ?.data
                    ?.childCount,
            )
            val request = requests.single()
            assertEquals(user.id, request.userId)
            assertEquals(listOf(collectionId), request.ids)
            assertEquals(listOf(StreamingCollections.TAG), request.tags)
            assertEquals(true, request.recursive)
            assertEquals(listOf(BaseItemKind.BOX_SET), request.includeItemTypes)
            assertTrue(ItemFields.TAGS in request.fields.orEmpty())
            assertTrue(ItemFields.GENRES in request.fields.orEmpty())
            assertTrue(ItemFields.TAGLINES in request.fields.orEmpty())
            assertFalse(ItemFields.CHILD_COUNT in request.fields.orEmpty())
            release.complete(Unit)
            advanceUntilIdle()
            assertEquals(
                movieId,
                vm.state.value.items
                    .single()
                    ?.id,
            )
            assertEquals(
                1,
                vm.state.value.collection
                    ?.data
                    ?.childCount,
            )
        }

    @Test
    fun `an empty targeted reply falls back to the same viewers tagged listing before publication`() =
        runTest(dispatcher) {
            val service = selectService()
            val release = CompletableDeferred<Unit>()
            coEvery { GetItemsRequestHandler.execute(api, match { it.tags?.contains(StreamingCollections.TAG) == true }) } coAnswers {
                val request = secondArg<GetItemsRequest>()
                requests.add(request)
                if (request.ids != null) {
                    successQueryResult()
                } else {
                    release.await()
                    successQueryResult(listOf(service.copy(id = UUID.randomUUID()), service))
                }
            }
            val vm = create()
            advanceUntilIdle()
            assertTrue(
                vm.state.value.items
                    .isEmpty(),
            )
            assertEquals(2, requests.size)
            assertEquals(user.id, requests.first().userId)
            assertEquals(listOf(collectionId), requests.first().ids)
            assertEquals(requests.first().copy(ids = null), requests.last())
            release.complete(Unit)
            advanceUntilIdle()
            assertEquals(
                movieId,
                vm.state.value.items
                    .single()
                    ?.id,
            )
            assertEquals(
                1,
                vm.state.value.collection
                    ?.data
                    ?.childCount,
            )
        }

    @Test
    fun `a denied targeted header never widens the request or publishes the local list`() =
        runTest(dispatcher) {
            selectService()
            coEvery { GetItemsRequestHandler.execute(api, any()) } coAnswers {
                requests.add(secondArg())
                throw InvalidStatusException(403)
            }
            val vm = create()
            advanceUntilIdle()
            assertEquals(listOf(collectionId), requests.single().ids)
            assertTrue(
                vm.state.value.items
                    .isEmpty(),
            )
            assertTrue(vm.state.value.loadingState is LoadingState.Error)
        }

    @Test
    fun `an untagged row cannot confirm the clicked service`() =
        runTest(dispatcher) {
            val service = selectService()
            coEvery { GetItemsRequestHandler.execute(api, any()) } returns successQueryResult(listOf(service.copy(tags = emptyList())))
            val vm = create()
            advanceUntilIdle()
            assertTrue(
                vm.state.value.items
                    .isEmpty(),
            )
            assertTrue(vm.state.value.loadingState is LoadingState.Error)
        }

    @Test
    fun `switch to Top 10 before confirmation waits and counts all verified members`() =
        runTest(dispatcher) {
            val service = selectService()
            val release = CompletableDeferred<Unit>()
            coEvery { GetItemsRequestHandler.execute(api, match { it.tags?.contains(StreamingCollections.TAG) == true }) } coAnswers {
                release.await()
                successQueryResult(listOf(service))
            }
            val title = BaseItem(BaseItemDto(id = movieId, name = "Top movie", type = BaseItemKind.MOVIE))
            coEvery { quickLists.rankedProgress(user.id, collectionId, any(), StreamingQuickList.TOP_10, any()) } returns
                StreamingQuickListService.Progress(listOf(title), complete = true, memberTotal = 19)
            val vm = create()
            advanceUntilIdle()
            vm.changeQuickList(StreamingQuickList.TOP_10)
            advanceUntilIdle()
            assertNull(
                vm.state.value.collection
                    ?.data
                    ?.childCount,
            )
            assertTrue(
                vm.state.value.items
                    .isEmpty(),
            )
            release.complete(Unit)
            advanceUntilIdle()
            assertEquals(StreamingQuickList.TOP_10, vm.state.value.quickList)
            assertEquals(
                19,
                vm.state.value.collection
                    ?.data
                    ?.childCount,
            )
            assertEquals(
                movieId,
                vm.state.value.items
                    .single()
                    ?.id,
            )
        }

    @Test
    fun `profile switch during confirmation discards the tile and waiting list`() =
        runTest(dispatcher) {
            val service = selectService()
            val release = CompletableDeferred<Unit>()
            coEvery { GetItemsRequestHandler.execute(api, any()) } coAnswers {
                release.await()
                successQueryResult(listOf(service))
            }
            val vm = create()
            advanceUntilIdle()
            assertTrue(vm.state.value.isStreaming)
            epoch.value++
            release.complete(Unit)
            advanceUntilIdle()
            assertNull(vm.state.value.collection)
            assertTrue(
                vm.state.value.items
                    .isEmpty(),
            )
            assertNull(vm.state.value.quickListLoading)
        }

    @Test
    fun `a removed service tag switches to the ordinary collection and closes the unused check`() =
        runTest(dispatcher) {
            selectService()
            var closed = false
            every { quickLists.opening(user.id, collectionId) } returns AutoCloseable { closed = true }
            collectionTag = "Ordinary"
            coEvery { GetItemsRequestHandler.execute(api, match { it.tags?.contains(StreamingCollections.TAG) == true }) } returns
                successQueryResult()
            val vm = create()
            advanceUntilIdle()
            assertTrue(closed)
            assertFalse(vm.state.value.isStreaming)
            assertNull(vm.state.value.quickList)
            assertNull(vm.state.value.quickListLoading)
            assertTrue(requests.any { it.parentId == collectionId })
        }

    @Test
    fun `a missing service never publishes its saved members`() =
        runTest(dispatcher) {
            selectService()
            coEvery { GetItemsRequestHandler.execute(api, any()) } returns successQueryResult()
            val vm = create()
            advanceUntilIdle()
            assertTrue(
                vm.state.value.items
                    .isEmpty(),
            )
            assertTrue(vm.state.value.loadingState is LoadingState.Error)
        }

    @Test
    fun `Streaming opens as posters and sends member scoped Movie Series queries`() =
        runTest(dispatcher) {
            val model = create()
            advanceUntilIdle()
            assertFalse(model.state.value.viewOptions.separateTypes)
            assertEquals(AspectRatio.TALL, model.state.value.viewOptions.cardViewOptions.aspectRatio)
            assertEquals(ViewOptionImageType.PRIMARY, model.state.value.viewOptions.cardViewOptions.imageType)
            assertEquals(listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES), requests.last().includeItemTypes)
            assertEquals(listOf(ItemSortBy.PREMIERE_DATE), requests.last().sortBy)
            assertEquals(listOf(SortOrder.DESCENDING), requests.last().sortOrder)
            listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES, null).forEach { type ->
                model.changeFilter(GetItemsFilter(includeItemTypes = type?.let { listOf(it) }))
                advanceUntilIdle()
                assertEquals(type?.let { listOf(it) } ?: StreamingCollections.types, requests.last().includeItemTypes)
            }
            listOf(ItemSortBy.SORT_NAME, ItemSortBy.DATE_CREATED, ItemSortBy.PREMIERE_DATE).forEach { sort ->
                model.changeSort(SortAndDirection(sort, SortOrder.DESCENDING))
                advanceUntilIdle()
                assertEquals(listOf(sort), requests.last().sortBy)
                assertEquals(listOf(SortOrder.DESCENDING), requests.last().sortOrder)
            }
            requests.forEach {
                assertEquals(user.id, it.userId)
                assertEquals(collectionId, it.parentId)
                assertEquals(false, it.recursive)
                assertNull(it.tags)
            }
        }

    @Test
    fun `Reopening a collection fetches fresh contents with saved filter and sort`() =
        runTest(dispatcher) {
            val first = create()
            advanceUntilIdle()
            first.changeFilter(GetItemsFilter(includeItemTypes = listOf(BaseItemKind.SERIES)))
            advanceUntilIdle()
            first.changeSort(SortAndDirection(ItemSortBy.DATE_CREATED, SortOrder.DESCENDING))
            advanceUntilIdle()
            val before = requests.size
            store.clear()
            create()
            advanceUntilIdle()
            assertTrue(requests.size > before)
            assertEquals(listOf(BaseItemKind.SERIES), requests.last().includeItemTypes)
            assertEquals(listOf(ItemSortBy.DATE_CREATED), requests.last().sortBy)
        }

    private fun title(
        name: String,
        type: BaseItemKind,
    ) = BaseItem(BaseItemDto(id = UUID.randomUUID(), name = name, type = type))

    /** Newest first: a movie, a show, an older movie */
    private val members by lazy {
        listOf(
            title("New movie", BaseItemKind.MOVIE),
            title("New show", BaseItemKind.SERIES),
            title("Older movie", BaseItemKind.MOVIE),
        )
    }

    private val movies = GetItemsFilter(includeItemTypes = listOf(BaseItemKind.MOVIE))
    private val shows = GetItemsFilter(includeItemTypes = listOf(BaseItemKind.SERIES))

    private fun ids(vm: CollectionViewModel) =
        vm.state.value.items
            .map { it?.id }

    /** Status re-checks sent so far (requests by title id) */
    private fun statusChecks() = requests.count { !it.ids.isNullOrEmpty() && it.tags.isNullOrEmpty() }

    /** An adult opens the clicked service; the service answers with its complete, counted list of [members] */
    private fun TestScope.openService(activateBeforeAnswer: Boolean = false): CollectionViewModel {
        val service = selectService()
        coEvery { GetItemsRequestHandler.execute(api, match { it.tags?.contains(StreamingCollections.TAG) == true }) } returns
            successQueryResult(listOf(service))
        every { quickLists.newest(user.id, collectionId, null) } returns
            flowOf(
                StreamingQuickListService.Progress(members, complete = true, memberTotal = members.size, reusable = { currentSnapshot }),
            )
        val vm = create()
        if (activateBeforeAnswer) vm.pageActive()
        advanceUntilIdle()
        assertEquals(members.map { it.id }, ids(vm))
        assertEquals(
            members.size,
            vm.state.value.collection
                ?.data
                ?.childCount,
        )
        return vm
    }

    @Test
    fun `type buttons show the verified titles in the same state change and repeat no request`() =
        runTest(dispatcher) {
            val vm = openService()
            assertSame(members, vm.state.value.items)
            assertEquals(1, statusChecks())

            vm.changeFilter(movies)
            // No collector pass in between: the filter and its titles changed together
            assertEquals(movies, vm.state.value.itemFilter)
            assertEquals(listOf(members[0].id, members[2].id), ids(vm))
            assertEquals(LoadingState.Success, vm.state.value.loadingState)
            assertNull(vm.state.value.quickListLoading)
            assertEquals(
                members.size,
                vm.state.value.collection
                    ?.data
                    ?.childCount,
            )
            val shown = vm.state.value.items
            advanceUntilIdle()
            // The collector leaves this exact selection in place
            assertSame(shown, vm.state.value.items)

            vm.changeFilter(shows)
            assertEquals(listOf(members[1].id), ids(vm))
            advanceUntilIdle()
            vm.changeFilter(GetItemsFilter())
            assertSame(members, vm.state.value.items)
            advanceUntilIdle()
            assertSame(members, vm.state.value.items)

            verify(exactly = 1) { quickLists.newest(any(), any(), any()) }
            assertEquals(1, statusChecks())
        }

    @Test
    fun `verified rankings switch in place and Top 10 fills after narrowing without another service call`() =
        runTest(dispatcher) {
            val vm = openService()
            val top = List(10) { title("Movie $it", BaseItemKind.MOVIE) } + List(12) { title("Show $it", BaseItemKind.SERIES) }
            val orders =
                mapOf(
                    StreamingQuickList.TOP_10 to top,
                    StreamingQuickList.POPULAR to members.reversed(),
                    StreamingQuickList.TRENDING to members.drop(1),
                )
            orders.forEach { (list, order) ->
                coEvery { quickLists.rankedProgress(user.id, collectionId, any(), list, GetItemsFilter()) } returns
                    StreamingQuickListService.Progress(order, complete = true, memberTotal = 25, reusable = { true })
                vm.changeQuickList(list)
                advanceUntilIdle()
            }
            val checks = statusChecks()
            for ((list, order) in orders) {
                vm.changeQuickList(list)
                val expected = if (list == StreamingQuickList.TOP_10) order.take(10) else order
                assertEquals(expected.map { it.id }, ids(vm))
                assertEquals(LoadingState.Success, vm.state.value.loadingState)
                assertNull(vm.state.value.quickListLoading)
                advanceUntilIdle()
                vm.changeFilter(shows)
                assertEquals(order.filter { it.type == BaseItemKind.SERIES }.take(10).map { it.id }, ids(vm))
                assertEquals(
                    25,
                    vm.state.value.collection
                        ?.data
                        ?.childCount,
                )
                assertNull(vm.state.value.quickListLoading)
                advanceUntilIdle()
                vm.changeFilter(GetItemsFilter())
                advanceUntilIdle()
            }
            // Only the newly revealed shows needed a status check.
            assertEquals(checks + 1, statusChecks())
            coVerify(exactly = 3) { quickLists.rankedProgress(any(), any(), any(), any(), any()) }
        }

    @Test
    fun `expired type choices keep the current cards and signal the pending ranked reply`() =
        runTest(dispatcher) {
            val vm = openService()
            val list = StreamingQuickList.TRENDING
            var fresh = true
            val answer = StreamingQuickListService.Progress(members, complete = true, memberTotal = members.size, reusable = { fresh })
            coEvery { quickLists.rankedProgress(user.id, collectionId, any(), list, any()) } returns answer
            vm.changeQuickList(list)
            advanceUntilIdle()
            fresh = false
            val next = CompletableDeferred<Unit>()
            coEvery { quickLists.rankedProgress(user.id, collectionId, any(), list, any()) } coAnswers {
                next.await()
                answer
            }
            vm.changeFilter(shows)
            advanceUntilIdle()
            assertEquals(list, vm.state.value.quickListLoading)
            assertEquals(members.map { it.id }, ids(vm))
            next.complete(Unit)
            advanceUntilIdle()
            assertNull(vm.state.value.quickListLoading)
            assertEquals(listOf(members[1].id), ids(vm))
        }

    @Test
    fun `Top 10 with an advanced filter looks ahead only until ten matches are available`() =
        runTest(dispatcher) {
            val vm = openService()
            val list = StreamingQuickList.TOP_10
            val all = List(47) { title("Order $it", BaseItemKind.MOVIE) }
            val allowed = all.drop(16)
            val chunks = mutableListOf<Int>()
            coEvery { quickLists.rankedProgress(user.id, collectionId, any(), list, any()) } returns
                StreamingQuickListService.Progress(all, complete = true, memberTotal = all.size, reusable = { true })
            vm.changeQuickList(list)
            advanceUntilIdle()
            val favorites = GetItemsFilter(favorite = true)
            every { quickLists.canFilterLocally(favorites) } returns false
            coEvery { GetItemsRequestHandler.execute(api, match { it.isFavorite == true }) } coAnswers {
                val ids = secondArg<GetItemsRequest>().ids.orEmpty()
                chunks.add(ids.size)
                successQueryResult(allowed.filter { it.id in ids }.reversed().map { it.data })
            }
            vm.changeFilter(favorites)
            advanceUntilIdle()
            assertEquals(listOf(20, 20), chunks)
            assertEquals(allowed.take(10).map { it.id }, ids(vm))
            assertEquals(
                47,
                vm.state.value.collection
                    ?.data
                    ?.childCount,
            )
        }

    @Test
    fun `an expired ranking waits for its replacement and a denial drops every button answer`() =
        runTest(dispatcher) {
            val vm = openService()
            var fresh = true
            val list = StreamingQuickList.POPULAR
            coEvery { quickLists.rankedProgress(user.id, collectionId, any(), list, any()) } returns
                StreamingQuickListService.Progress(members.reversed(), complete = true, memberTotal = members.size, reusable = { fresh })
            vm.changeQuickList(list)
            advanceUntilIdle()
            fresh = false
            coEvery { quickLists.rankedProgress(user.id, collectionId, any(), list, any()) } throws InvalidStatusException(403)
            vm.changeFilter(movies)
            assertEquals(members.reversed().map { it.id }, ids(vm))
            advanceUntilIdle()
            assertTrue(vm.state.value.loadingState is LoadingState.Error)
            assertNull(vm.state.value.quickListLoading)
            assertTrue(
                vm.state.value.items
                    .isEmpty(),
            )
            vm.changeQuickList(StreamingQuickList.NEW)
            assertTrue(
                vm.state.value.items
                    .isEmpty(),
            )
            coVerify(exactly = 2) { quickLists.rankedProgress(any(), any(), any(), any(), any()) }
        }

    @Test
    fun `going back to NEW from a ranked list shows the verified titles at once`() =
        runTest(dispatcher) {
            val vm = openService()
            coEvery { quickLists.rankedProgress(user.id, collectionId, any(), StreamingQuickList.TOP_10, any()) } returns
                StreamingQuickListService.Progress(listOf(members[2]), complete = true, memberTotal = members.size)
            vm.changeQuickList(StreamingQuickList.TOP_10)
            advanceUntilIdle()
            assertEquals(listOf(members[2].id), ids(vm))
            // Pressing the selected list again goes back to NEW
            vm.changeQuickList(StreamingQuickList.TOP_10)
            assertEquals(StreamingQuickList.NEW, vm.state.value.quickList)
            assertSame(members, vm.state.value.items)
            assertEquals(LoadingState.Success, vm.state.value.loadingState)
            advanceUntilIdle()
            assertSame(members, vm.state.value.items)
        }

    @Test
    fun `a kid session's type buttons wait for the service's own narrowed list`() =
        runTest(dispatcher) {
            val kid = user.copy(policyState = PolicyState.KID)
            every { repository.currentUser } returns kid
            every { repository.currentUserFlow } returns MutableStateFlow(kid)
            every { quickLists.canFilterLocally(any()) } returns true
            // A kid's list comes uncounted, its titles already checked against the rules
            every { quickLists.newest(kid.id, collectionId, null) } returns
                flowOf(StreamingQuickListService.Progress(members, complete = true, takenAt = System.currentTimeMillis()))
            val narrowed = listOf(members[0])
            every { quickLists.newest(kid.id, collectionId, listOf(BaseItemKind.MOVIE)) } returns
                flowOf(StreamingQuickListService.Progress(narrowed, complete = true, takenAt = System.currentTimeMillis()))
            val vm = create()
            advanceUntilIdle()
            assertTrue(vm.state.value.isStreaming)
            assertSame(members, vm.state.value.items)

            vm.changeFilter(movies)
            assertSame(members, vm.state.value.items)
            advanceUntilIdle()
            assertSame(narrowed, vm.state.value.items)
            verify { quickLists.newest(kid.id, collectionId, listOf(BaseItemKind.MOVIE)) }
        }

    @Test
    fun `after a failed or denied answer no type button shows the kept list`() =
        runTest(dispatcher) {
            val vm = openService()
            currentSnapshot = false
            every { quickLists.newest(user.id, collectionId, null) } returns flow { throw InvalidStatusException(403) }
            vm.changeFilter(movies)
            advanceUntilIdle()
            assertTrue(vm.state.value.loadingState is LoadingState.Error)
            assertTrue(
                vm.state.value.items
                    .isEmpty(),
            )
            vm.changeFilter(shows)
            assertTrue(
                vm.state.value.items
                    .isEmpty(),
            )
            advanceUntilIdle()
            assertTrue(vm.state.value.loadingState is LoadingState.Error)
            assertTrue(
                vm.state.value.items
                    .isEmpty(),
            )
        }

    /** Runs [block] with the message counted instead of shown */
    private suspend fun countingMessages(block: suspend (Toast) -> Unit) {
        val toast = mockk<Toast>(relaxed = true)
        mockkStatic(Toast::class)
        try {
            every { Toast.makeText(any(), any<CharSequence>(), any()) } returns toast
            block(toast)
        } finally {
            unmockkStatic(Toast::class)
        }
    }

    @Test
    fun `a whole list that fails to load falls back to the server's sorted pages`() =
        runTest(dispatcher) {
            val service = selectService()
            coEvery { GetItemsRequestHandler.execute(api, match { it.tags?.contains(StreamingCollections.TAG) == true }) } returns
                successQueryResult(listOf(service))
            every { quickLists.newest(user.id, collectionId, null) } returns flow { throw java.io.IOException("fixture") }
            val vm = create()
            advanceUntilIdle()
            assertEquals(LoadingState.Success, vm.state.value.loadingState)
            assertEquals(StreamingQuickList.NEW, vm.state.value.quickList)
            assertNull(vm.state.value.quickListLoading)
            assertEquals(1, vm.state.value.items.size)
            assertTrue(requests.any { it.parentId == collectionId })
        }

    @Test
    fun `Try again loads the titles of a page that ended on an error`() =
        runTest(dispatcher) {
            val vm = openService()
            currentSnapshot = false
            every { quickLists.newest(user.id, collectionId, null) } returns flow { throw InvalidStatusException(403) }
            vm.changeFilter(movies)
            advanceUntilIdle()
            assertTrue(vm.state.value.loadingState is LoadingState.Error)
            assertTrue(vm.state.value.canRetry)
            every { quickLists.newest(user.id, collectionId, null) } returns
                flowOf(StreamingQuickListService.Progress(members, complete = true, memberTotal = members.size, reusable = { true }))
            vm.retry()
            advanceUntilIdle()
            assertEquals(LoadingState.Success, vm.state.value.loadingState)
            assertEquals(listOf(members[0].id, members[2].id), ids(vm))
        }

    @Test
    fun `a ranking that fails says so once and keeps the titles without another request`() =
        runTest(dispatcher) {
            countingMessages { toast ->
                val vm = openService()
                val before = requests.size
                val list = StreamingQuickList.POPULAR
                coEvery { quickLists.rankedProgress(user.id, collectionId, any(), list, any()) } throws InvalidStatusException(429)
                vm.changeQuickList(list)
                advanceUntilIdle()
                assertEquals(LoadingState.Success, vm.state.value.loadingState)
                assertEquals(StreamingQuickList.NEW, vm.state.value.quickList)
                assertNull(vm.state.value.quickListLoading)
                assertEquals(members.map { it.id }, ids(vm))
                assertEquals(before, requests.size)
                verify(exactly = 1) { toast.show() }
                verify(exactly = 1) { quickLists.newest(any(), any(), any()) }
                coVerify(exactly = 1) { quickLists.rankedProgress(any(), any(), any(), any(), any()) }
                // The buttons go on working
                vm.changeFilter(movies)
                advanceUntilIdle()
                assertEquals(listOf(members[0].id, members[2].id), ids(vm))
            }
        }

    @Test
    fun `a type button on an expired ranking goes back with its titles when the ranking fails`() =
        runTest(dispatcher) {
            countingMessages {
                val vm = openService()
                val list = StreamingQuickList.TRENDING
                var fresh = true
                coEvery { quickLists.rankedProgress(user.id, collectionId, any(), list, any()) } returns
                    StreamingQuickListService.Progress(members, complete = true, memberTotal = members.size, reusable = { fresh })
                vm.changeQuickList(list)
                advanceUntilIdle()
                fresh = false
                coEvery { quickLists.rankedProgress(user.id, collectionId, any(), list, any()) } throws java.io.IOException("fixture")
                vm.changeFilter(shows)
                advanceUntilIdle()
                assertEquals(list, vm.state.value.quickList)
                assertEquals(GetItemsFilter(), vm.state.value.itemFilter)
                assertEquals(members.map { it.id }, ids(vm))
                assertEquals(LoadingState.Success, vm.state.value.loadingState)
                assertNull(vm.state.value.quickListLoading)
                coVerify(exactly = 2) { quickLists.rankedProgress(any(), any(), any(), any(), any()) }
            }
        }

    @Test
    fun `a service opened with a saved filter shows how many titles it has`() =
        runTest(dispatcher) {
            val service = selectService()
            val favorites = GetItemsFilter(favorite = true)
            every { quickLists.canFilterLocally(favorites) } returns false
            saved.value = LibraryDisplayInfo(user, collectionId, ItemSortBy.PREMIERE_DATE, SortOrder.DESCENDING, favorites, null)
            coEvery { GetItemsRequestHandler.execute(api, match { it.tags?.contains(StreamingCollections.TAG) == true }) } returns
                successQueryResult(listOf(service))
            val counted = CompletableDeferred<Unit>()
            every { quickLists.opening(user.id, collectionId) } returns
                StreamingQuickListService.Opening(
                    null,
                    {
                        counted.await()
                        97
                    },
                ) {}
            val vm = create()
            advanceUntilIdle()
            assertEquals(favorites, vm.state.value.itemFilter)
            assertEquals(LoadingState.Success, vm.state.value.loadingState)

            fun shownCount() =
                vm.state.value.collection
                    ?.data
                    ?.childCount
            // The tile's count until the server's own answer is in
            assertEquals(99, shownCount())
            counted.complete(Unit)
            advanceUntilIdle()
            assertEquals(97, shownCount())
        }

    @Test
    fun `after a profile switch a type button never narrows the old session's list`() =
        runTest(dispatcher) {
            val vm = openService()
            epoch.value++
            vm.changeFilter(movies)
            assertSame(members, vm.state.value.items)
            advanceUntilIdle()
            assertSame(members, vm.state.value.items)
        }

    @Test
    fun `a fast first list survives activation and the first filter does not repeat the status check`() =
        runTest(dispatcher) {
            val vm = openService()
            assertEquals(1, statusChecks())
            vm.pageActive()
            advanceUntilIdle()
            vm.changeFilter(movies)
            assertEquals(listOf(members[0].id, members[2].id), ids(vm))
            advanceUntilIdle()
            assertEquals(1, statusChecks())
            verify(exactly = 1) { quickLists.newest(any(), any(), any()) }
        }

    @Test
    fun `activation before the list arrives still checks visible titles once and keeps the first choice local`() =
        runTest(dispatcher) {
            val vm = openService(activateBeforeAnswer = true)
            assertEquals(1, statusChecks())
            vm.changeFilter(shows)
            assertEquals(listOf(members[1].id), ids(vm))
            advanceUntilIdle()
            assertEquals(1, statusChecks())
            verify(exactly = 1) { quickLists.newest(any(), any(), any()) }
        }

    @Test
    fun `a page first loaded behind another title rechecks status and drops the hidden selection`() =
        runTest(dispatcher) {
            val vm = openService()
            vm.pageInactive()
            vm.pageActive()
            advanceUntilIdle()
            assertEquals(2, statusChecks())
            vm.changeFilter(movies)
            assertSame(members, vm.state.value.items)
            advanceUntilIdle()
            verify(exactly = 2) { quickLists.newest(any(), any(), any()) }
            assertEquals(listOf(members[0].id, members[2].id), ids(vm))
        }

    @Test
    fun `back on the page the next type button asks the service, the one after answers at once`() =
        runTest(dispatcher) {
            val vm = openService(activateBeforeAnswer = true)
            vm.pageActive()
            advanceUntilIdle()
            assertEquals(2, statusChecks())
            vm.changeFilter(movies)
            // Titles may have been marked elsewhere meanwhile: no answer from the kept list
            assertSame(members, vm.state.value.items)
            advanceUntilIdle()
            assertEquals(listOf(members[0].id, members[2].id), ids(vm))
            vm.changeFilter(shows)
            assertEquals(listOf(members[1].id), ids(vm))
        }

    @Test
    fun `a re-checked status stays on the type buttons' lists`() =
        runTest(dispatcher) {
            val first = members[0]
            val watched =
                UserItemDataDto(playbackPositionTicks = 0L, playCount = 1, isFavorite = false, played = true, key = "k", itemId = first.id)
            coEvery { GetItemsRequestHandler.execute(api, match { !it.ids.isNullOrEmpty() }) } answers {
                requests.add(secondArg())
                successQueryResult(listOf(first.data.copy(userData = watched)))
            }
            every { quickLists.statusRechecked(any(), any(), any(), any()) } answers { secondArg() }
            val vm = openService()
            assertEquals(
                true,
                vm.state.value.items[0]
                    ?.data
                    ?.userData
                    ?.played,
            )
            verify { quickLists.statusRechecked(user.id, mapOf(first.id to watched), any(), epoch.value) }

            vm.changeFilter(movies)
            assertEquals(
                true,
                vm.state.value.items[0]
                    ?.data
                    ?.userData
                    ?.played,
            )
            advanceUntilIdle()
            assertEquals(listOf(first.id, members[2].id), ids(vm))
            assertEquals(
                true,
                vm.state.value.items[0]
                    ?.data
                    ?.userData
                    ?.played,
            )
            assertEquals(1, statusChecks())
        }

    @Test
    fun `a late check cannot replace a local favorite on the card or the next type selection`() =
        runTest(dispatcher) {
            val first = members[0]
            val other = members[2]
            val stale =
                UserItemDataDto(playbackPositionTicks = 0L, playCount = 0, isFavorite = false, played = false, key = "a", itemId = first.id)
            val favorite = stale.copy(isFavorite = true)
            val watched = stale.copy(itemId = other.id, key = "b", played = true, playCount = 1)
            val release = CompletableDeferred<Unit>()
            var revision = 7L
            every { quickLists.statusRevision() } answers { revision }
            every { quickLists.statusRechecked(any(), any(), any(), any()) } answers { secondArg() }
            coEvery { favoriteWatchManager.setFavorite(first.id, true) } returns favorite
            coEvery { GetItemsRequestHandler.execute(api, match { !it.ids.isNullOrEmpty() && it.tags.isNullOrEmpty() }) } coAnswers {
                requests.add(secondArg())
                release.await()
                successQueryResult(listOf(first.data.copy(userData = stale), other.data.copy(userData = watched)))
            }
            val vm = openService()
            assertEquals(1, statusChecks())
            vm.setFavorite(first.id, true, null)
            advanceUntilIdle()
            revision++
            assertEquals(
                favorite,
                vm.state.value.items[0]
                    ?.data
                    ?.userData,
            )

            release.complete(Unit)
            advanceUntilIdle()
            verify(exactly = 1) { quickLists.statusRechecked(user.id, mapOf(other.id to watched), 7L, epoch.value) }
            assertEquals(
                favorite,
                vm.state.value.items[0]
                    ?.data
                    ?.userData,
            )
            assertEquals(
                watched,
                vm.state.value.items[2]
                    ?.data
                    ?.userData,
            )
            // Leave the mock list reusable to expose any stale write to the page's own overlay.
            vm.changeFilter(movies)
            assertEquals(
                listOf(favorite, watched),
                vm.state.value.items
                    .map { it?.data?.userData },
            )
            advanceUntilIdle()
            assertEquals(1, statusChecks())
            verify(exactly = 1) { quickLists.newest(any(), any(), any()) }
        }

    @Test
    fun `a status rejected by the service never reaches the page or the next type selection`() =
        runTest(dispatcher) {
            val first = members[0]
            val stale =
                UserItemDataDto(playbackPositionTicks = 0L, playCount = 0, isFavorite = false, played = false, key = "a", itemId = first.id)
            coEvery { GetItemsRequestHandler.execute(api, match { !it.ids.isNullOrEmpty() && it.tags.isNullOrEmpty() }) } answers {
                requests.add(secondArg())
                successQueryResult(listOf(first.data.copy(userData = stale)))
            }
            every { quickLists.statusRechecked(any(), any(), any(), any()) } returns emptyMap()
            val vm = openService()
            verify { quickLists.statusRechecked(user.id, mapOf(first.id to stale), any(), epoch.value) }
            assertNull(
                vm.state.value.items[0]
                    ?.data
                    ?.userData,
            )
            vm.changeFilter(movies)
            assertNull(
                vm.state.value.items[0]
                    ?.data
                    ?.userData,
            )
            advanceUntilIdle()
            assertEquals(1, statusChecks())
        }

    private fun adultUserDto(): UserDto {
        val policy =
            mockk<UserPolicy> {
                every { isDisabled } returns false
                every { maxParentalRating } returns null
                every { enableAllFolders } returns true
            }
        return mockk {
            every { id } returns user.id
            every { this@mockk.policy } returns policy
        }
    }

    @Test
    fun `streaming preview seeds synchronously and skips theme song`() =
        runTest(dispatcher) {
            val service = selectService()
            coEvery { GetItemsRequestHandler.execute(api, match { it.tags?.contains(StreamingCollections.TAG) == true }) } returns
                successQueryResult(listOf(service))
            val vm = create()
            // Populated synchronously before any coroutine executes!
            assertEquals(
                collectionId,
                vm.state.value.collection
                    ?.id,
            )
            assertTrue(vm.state.value.isStreaming)
            assertEquals(StreamingQuickList.NEW, vm.state.value.quickList)
            assertEquals(StreamingCollections.justWatch("Netflix"), vm.state.value.justWatch)
            assertFalse(vm.state.value.verified)
            advanceUntilIdle()
            assertTrue(vm.state.value.verified)
            verify(exactly = 0) { themeSongPlayer.playThemeFor(any(), any()) }
        }

    @Test
    fun `status overlay preserves item reference identity across All and Movies switches`() =
        runTest(dispatcher) {
            val first = members[0]
            val watched =
                UserItemDataDto(playbackPositionTicks = 0L, playCount = 1, isFavorite = false, played = true, key = "k", itemId = first.id)
            coEvery { GetItemsRequestHandler.execute(api, match { !it.ids.isNullOrEmpty() && it.tags.isNullOrEmpty() }) } answers {
                requests.add(secondArg())
                successQueryResult(listOf(first.data.copy(userData = watched)))
            }
            every { quickLists.statusRechecked(any(), any(), any(), any()) } answers { secondArg() }
            val vm = openService()
            val allFirst = vm.state.value.items[0]
            assertEquals(true, allFirst?.played)
            vm.changeFilter(movies)
            val moviesList = vm.state.value.items
            assertSame(allFirst, moviesList[0])
            vm.changeFilter(GetItemsFilter())
            assertSame(allFirst, vm.state.value.items[0])
            vm.changeFilter(movies)
            // Zero-allocation cached list returned on repeated switch with same status version.
            assertSame(moviesList, vm.state.value.items)
        }

    @Test
    fun `prebuilt rankings make first POPULAR and TOP_10 switch instant without loading flash`() =
        runTest(dispatcher) {
            val popularOrder = members.reversed()
            val topOrder = listOf(members[2], members[0])
            coEvery { quickLists.prebuildRankings(user.id, collectionId, any()) } returns
                mapOf(
                    StreamingQuickList.POPULAR to
                        StreamingQuickListService.Progress(popularOrder, complete = true, memberTotal = members.size, reusable = { true }),
                    StreamingQuickList.TOP_10 to
                        StreamingQuickListService.Progress(topOrder, complete = true, memberTotal = members.size, reusable = { true }),
                )
            val vm = openService()
            vm.changeQuickList(StreamingQuickList.POPULAR)
            assertEquals(StreamingQuickList.POPULAR, vm.state.value.quickList)
            assertEquals(LoadingState.Success, vm.state.value.loadingState)
            assertNull(vm.state.value.quickListLoading)
            assertEquals(popularOrder.map { it.id }, ids(vm))
            coVerify(exactly = 0) { quickLists.rankedProgress(any(), any(), any(), any(), any()) }
        }

    @Test
    fun `non-streaming adult box set seeds preview, loads fast header and 48-item grid in parallel, and caches in memory`() =
        runTest(dispatcher) {
            val boxSet =
                BaseItemDto(
                    id = collectionId,
                    name = "Marvel Collection",
                    type = BaseItemKind.BOX_SET,
                    tags = emptyList(),
                    canDelete = true,
                )
            val adultUser = user.copy(policyState = PolicyState.ADULT)
            every { repository.currentUser } returns adultUser
            every { repository.currentUserDto } returns adultUserDto()
            every { nav.backStack } returns mutableListOf(Destination.MediaItem(BaseItem(boxSet, false)))

            coEvery { GetItemsRequestHandler.execute(api, match { it.ids == listOf(collectionId) && it.isFavorite == true }) } answers {
                requests.add(secondArg())
                successQueryResult(listOf(boxSet))
            }
            coEvery { GetItemsRequestHandler.execute(api, match { it.ids == listOf(collectionId) && it.isFavorite == null }) } answers {
                requests.add(secondArg())
                successQueryResult(listOf(boxSet))
            }
            val vm = create()
            // Synchronous preview with canDelete disabled until server verification completes.
            assertEquals(
                collectionId,
                vm.state.value.collection
                    ?.id,
            )
            assertFalse(vm.state.value.verified)
            assertFalse(vm.canDelete(vm.state.value.collection!!, mockk(relaxed = true)))

            advanceUntilIdle()
            assertTrue(vm.state.value.verified)
            assertTrue(
                vm.state.value.collection
                    ?.favorite == true,
            )
            assertEquals(
                1,
                vm.state.value.collection
                    ?.data
                    ?.childCount,
            )
            val memberReq = requests.first { it.parentId == collectionId }
            assertEquals(48, memberReq.limit)
            assertFalse(ItemFields.OVERVIEW in memberReq.fields.orEmpty())
            assertEquals(listOf(ImageType.PRIMARY), memberReq.enableImageTypes)
            assertEquals(1, memberReq.imageTypeLimit)
            coVerify(exactly = 0) { userApi.getItem(any(), any()) }

            // Reopening within 90s restores synchronously from CollectionDetailsMemory!
            store.clear()
            val reopened = create()
            assertEquals(LoadingState.Success, reopened.state.value.loadingState)
            assertEquals(1, reopened.state.value.items.size)
            assertEquals(
                movieId,
                reopened.state.value.items[0]
                    ?.id,
            )
            // After HomeFreshness moves, memory is invalidated.
            HomeFreshness.changed()
            store.clear()
            val afterMutation = create()
            assertEquals(LoadingState.Loading, afterMutation.state.value.loadingState)
        }

    /** Opens an ordinary collection's page from its tile, as an adult */
    private fun openBoxSet(tileStatus: UserItemDataDto? = null): BaseItemDto {
        val boxSet = BaseItemDto(id = collectionId, name = "Marvel Collection", type = BaseItemKind.BOX_SET, tags = emptyList())
        every { repository.currentUser } returns user.copy(policyState = PolicyState.ADULT)
        every { repository.currentUserDto } returns adultUserDto()
        every { nav.backStack } returns mutableListOf(Destination.MediaItem(BaseItem(boxSet.copy(userData = tileStatus), false)))
        return boxSet
    }

    private fun status(
        played: Boolean,
        favorite: Boolean,
    ) = UserItemDataDto(
        playbackPositionTicks = 0L,
        playCount = 0,
        isFavorite = favorite,
        played = played,
        key = collectionId.toString(),
        itemId = collectionId,
    )

    private fun isStatusRequest(request: GetItemsRequest) = request.ids == listOf(collectionId) && request.enableUserData == true

    @Test
    fun `an ordinary collection learns its watched state without holding up the page`() =
        runTest(dispatcher) {
            val boxSet = openBoxSet()
            coEvery { GetItemsRequestHandler.execute(api, match { it.ids == listOf(collectionId) }) } coAnswers {
                val request = secondArg<GetItemsRequest>()
                when {
                    isStatusRequest(request) -> {
                        delay(1_000)
                        successQueryResult(listOf(boxSet.copy(userData = status(played = true, favorite = false))))
                    }

                    request.isFavorite == true -> {
                        successQueryResult()
                    }

                    else -> {
                        successQueryResult(listOf(boxSet))
                    }
                }
            }
            val vm = create()
            testScheduler.advanceTimeBy(500)
            assertTrue(vm.state.value.verified)
            assertEquals(1, vm.state.value.items.size)
            // The menu may not call it unwatched yet
            assertFalse(vm.state.value.statusKnown)
            vm.awaitCollectionStatus()
            assertTrue(vm.state.value.statusKnown)
            assertEquals(
                true,
                vm.state.value.collection
                    ?.played,
            )
        }

    @Test
    fun `a failed favourite lookup does not read as not a favourite`() =
        runTest(dispatcher) {
            val boxSet = openBoxSet(tileStatus = status(played = false, favorite = true))
            coEvery { GetItemsRequestHandler.execute(api, match { it.ids == listOf(collectionId) }) } answers {
                val request = secondArg<GetItemsRequest>()
                if (isStatusRequest(request) || request.isFavorite == true) error("offline")
                successQueryResult(listOf(boxSet))
            }
            val vm = create()
            advanceUntilIdle()
            assertTrue(vm.state.value.verified)
            assertEquals(
                true,
                vm.state.value.collection
                    ?.favorite,
            )
            assertFalse(vm.state.value.statusKnown)
        }

    @Test
    fun `cards set to wide artwork ask for it`() =
        runTest(dispatcher) {
            val boxSet = openBoxSet()
            preferences =
                preferencesOf(
                    stringPreferencesKey("${user.id}_${CollectionViewModel.VIEW_OPTIONS_KEY}") to
                        """{"cardViewOptions":{"imageType":"THUMB"}}""",
                )
            coEvery { GetItemsRequestHandler.execute(api, match { it.ids == listOf(collectionId) }) } returns
                successQueryResult(listOf(boxSet))
            create()
            advanceUntilIdle()
            val members = requests.last { it.parentId == collectionId }
            assertTrue(ImageType.THUMB in members.enableImageTypes.orEmpty())
            assertTrue(ImageType.BACKDROP in members.enableImageTypes.orEmpty())

            // A page kept with its artwork isn't loaded again when the saved options arrive
            store.clear()
            val before = requests.count { it.parentId == collectionId && it.limit != 1 }
            val reopened = create()
            assertEquals(LoadingState.Success, reopened.state.value.loadingState)
            val kept = reopened.state.value.items
            advanceUntilIdle()
            assertSame(kept, reopened.state.value.items)
            // Only the quiet check, for the same artwork
            assertEquals(before + 1, requests.count { it.parentId == collectionId && it.limit != 1 })
            val check = requests.last { it.parentId == collectionId && it.limit != 1 }
            assertTrue(ImageType.BACKDROP in check.enableImageTypes.orEmpty())
        }

    @Test
    fun `an ordinary collection reopened from memory shows a title added on another device`() =
        runTest(dispatcher) {
            val boxSet = openBoxSet()
            val titles = mutableListOf(BaseItemDto(id = movieId, name = "Test movie", type = BaseItemKind.MOVIE))
            coEvery { GetItemsRequestHandler.execute(api, match { it.ids == listOf(collectionId) }) } returns
                successQueryResult(listOf(boxSet))
            coEvery { GetItemsRequestHandler.execute(api, match { it.parentId == collectionId }) } answers {
                successQueryResult(titles.toList())
            }
            create()
            advanceUntilIdle()
            store.clear()

            val added = UUID.randomUUID()
            titles.add(BaseItemDto(id = added, name = "Added on the phone", type = BaseItemKind.MOVIE))
            val reopened = create()
            assertEquals(LoadingState.Success, reopened.state.value.loadingState)
            assertEquals(
                listOf(movieId),
                reopened.state.value.items
                    .map { it?.id },
            )
            advanceUntilIdle()
            assertEquals(LoadingState.Success, reopened.state.value.loadingState)
            assertEquals(
                listOf(movieId, added),
                reopened.state.value.items
                    .map { it?.id },
            )
            assertEquals(
                2,
                reopened.state.value.collection
                    ?.data
                    ?.childCount,
            )
        }

    @Test
    fun `navigateTo stamps openingEpoch and openingUserId on MediaItem destinations`() =
        runTest(dispatcher) {
            val vm = openService()
            val dest = Destination.MediaItem(members[0])
            vm.navigateTo(dest)
            assertEquals(epoch.value, dest.openingEpoch)
            assertEquals(user.id, dest.openingUserId)
            verify(exactly = 1) { nav.navigateTo(dest) }
        }

    @Test
    fun `canReuseOnPop and onReopened revalidate adult streaming collection`() =
        runTest(dispatcher) {
            every { repository.currentUserDto } returns adultUserDto()
            val vm = openService()
            assertTrue(vm.canReuseOnPop())
            val dest = Destination.MediaItem(collectionId, BaseItemKind.BOX_SET).stampOpening(epoch.value, user.id)
            assertTrue(vm.onReopened(dest))
            assertFalse(vm.state.value.verified)
            assertEquals(LoadingState.Loading, vm.state.value.loadingState)
            assertTrue(
                vm.state.value.items
                    .isEmpty(),
            )
            advanceUntilIdle()
            assertTrue(vm.state.value.verified)
            assertEquals(LoadingState.Success, vm.state.value.loadingState)
            assertEquals(members.map { it.id }, ids(vm))
        }
}
