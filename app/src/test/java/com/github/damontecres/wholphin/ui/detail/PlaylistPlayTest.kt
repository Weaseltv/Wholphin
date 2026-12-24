package com.github.damontecres.wholphin.ui.detail

import androidx.lifecycle.ViewModelStore
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.services.LibraryDisplayInfoCache
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.successQueryResult
import com.github.damontecres.wholphin.ui.successResponse
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.playlistsApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.api.operations.ItemsApi
import org.jellyfin.sdk.api.operations.PlaylistsApi
import org.jellyfin.sdk.api.operations.UserLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.PlaylistUserPermissions
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.UUID

/** Play and Shuffle pressed while a playlist's page still opens */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistPlayTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val id = UUID.randomUUID()
    private val owner = JellyfinUser(1, UUID.randomUUID(), "test", UUID.randomUUID(), "test", policyState = PolicyState.ADULT)
    private val epoch = MutableStateFlow(1L)
    private val api = mockk<ApiClient>()
    private val itemsApi = mockk<ItemsApi>()
    private val userApi = mockk<UserLibraryApi>()
    private val playlistsApi = mockk<PlaylistsApi>()
    private val navigation = mockk<NavigationManager>(relaxed = true)
    private val displayInfo = mockk<LibraryDisplayInfoCache>()
    private val server = mockk<ServerRepository>()
    private val opened = CompletableDeferred<Unit>()
    private val played = mutableListOf<UUID>()

    @Before
    fun setup() {
        WholphinDispatchers.configure(dispatcher)
        every { server.currentUser } returns owner
        every { server.currentUserDto } returns null
        every { server.sessionEpoch } returns epoch
        every { navigation.backStack } returns mutableListOf(Destination.Home(), Destination.MediaItem(id, BaseItemKind.PLAYLIST))
        every { displayInfo.getCached(owner, id) } returns null
        coEvery { displayInfo.getItem(owner, id) } returns null
        every { api.itemsApi } returns itemsApi
        every { api.userLibraryApi } returns userApi
        every { api.playlistsApi } returns playlistsApi
        coEvery { itemsApi.getItems(any<GetItemsRequest>()) } returns successQueryResult()
        coEvery { playlistsApi.getPlaylistUser(id, owner.id) } returns successResponse(PlaylistUserPermissions(owner.id, true))
        coEvery { userApi.getItem(id) } coAnswers {
            opened.await()
            successResponse(BaseItemDto(id = id, type = BaseItemKind.PLAYLIST))
        }
    }

    @After
    fun cleanup() {
        store.clear()
        WholphinDispatchers.reset()
    }

    private fun open() =
        PlaylistViewModel(
            context = mockk(),
            api = api,
            navigationManager = navigation,
            mediaManagementService = mockk(relaxed = true),
            backdropService = mockk(relaxed = true),
            serverRepository = server,
            libraryDisplayInfoCache = displayInfo,
            favoriteWatchManager = mockk(),
            serverReportService = mockk(),
            filterOptionCache = mockk(),
            playlistCreator = mockk(),
            itemId = id,
        ).also { store.put("playlist", it) }

    @Test
    fun `Play pressed early starts once when the playlist has opened, and at once after that`() =
        runTest(dispatcher) {
            val model = open()
            model.whenVerified { played += it.id }
            model.whenVerified { played += it.id }
            advanceUntilIdle()
            assertEquals(emptyList<UUID>(), played)
            opened.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf(id), played)
            model.whenVerified { played += it.id }
            assertEquals(listOf(id, id), played)
        }

    @Test
    fun `leaving the page drops a waiting Play`() =
        runTest(dispatcher) {
            val model = open()
            model.whenVerified { played += it.id }
            advanceUntilIdle()
            model.cancelPendingPlay()
            opened.complete(Unit)
            advanceUntilIdle()
            assertEquals(emptyList<UUID>(), played)
        }

    @Test
    fun `another session or a failed read drops a waiting Play`() =
        runTest(dispatcher) {
            val model = open()
            model.whenVerified { played += it.id }
            advanceUntilIdle()
            epoch.value++
            opened.complete(Unit)
            advanceUntilIdle()
            assertEquals(emptyList<UUID>(), played)

            coEvery { userApi.getItem(id) } throws IllegalStateException("offline")
            val failing = open()
            failing.whenVerified { played += it.id }
            advanceUntilIdle()
            assertEquals(emptyList<UUID>(), played)
        }
}
