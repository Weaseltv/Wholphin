package com.github.damontecres.wholphin.leanback.detail

import android.app.Application
import android.view.View
import androidx.lifecycle.ViewModelStore
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.leanback.PageTestActivity
import com.github.damontecres.wholphin.leanback.shown
import com.github.damontecres.wholphin.services.LibraryDisplayInfoCache
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PlaylistCreationResult
import com.github.damontecres.wholphin.services.PlaylistCreator
import com.github.damontecres.wholphin.ui.detail.PlaylistViewModel
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.successQueryResult
import com.github.damontecres.wholphin.ui.successResponse
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.playlistsApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.MediaType
import org.jellyfin.sdk.model.api.PlaylistUserPermissions
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/** The real playlist page with two videos: what plays after a press is what the server's playlist holds */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
class PlaylistHeaderPlayTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val playlist = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.PLAYLIST, name = "Friday", mediaType = MediaType.VIDEO)
    private val first = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.MOVIE, name = "First")
    private val second = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.MOVIE, name = "Second")
    private val shuffled = listOf(second, first)
    private val owner = JellyfinUser(1, UUID.randomUUID(), "test", UUID.randomUUID(), "test", policyState = PolicyState.ADULT)
    private val server = mockk<ServerRepository>()
    private val api = mockk<ApiClient>()
    private val navigation = mockk<NavigationManager>(relaxed = true)
    private val opened = mutableListOf<Destination>()
    private lateinit var activity: PageTestActivity

    @Before
    fun setUp() {
        WholphinDispatchers.configure(dispatcher)
        every { server.currentUser } returns owner
        every { server.currentUserDto } returns null
        every { server.sessionEpoch } returns MutableStateFlow(1L)
        every { api.itemsApi } returns
            mockk {
                coEvery { getItems(any<GetItemsRequest>()) } answers {
                    val request = firstArg<GetItemsRequest>()
                    val videos = if (request.sortBy == listOf(ItemSortBy.RANDOM)) shuffled else listOf(first, second)
                    successQueryResult(videos.drop(request.startIndex ?: 0), videos.size)
                }
            }
        every { api.userLibraryApi } returns
            mockk {
                for (item in listOf(playlist, first, second)) coEvery { getItem(item.id) } returns successResponse(item)
            }
        every { api.playlistsApi } returns
            mockk { coEvery { getPlaylistUser(any(), any()) } returns successResponse(PlaylistUserPermissions(owner.id, false)) }
        every { navigation.backStack } returns mutableListOf(Destination.Home())
        every { navigation.navigateTo(any()) } answers { opened += firstArg<Destination>() }
        activity = PageTestActivity.open()
    }

    @After
    fun tearDown() {
        activity.finish()
        store.clear()
        PageTestActivity.reset()
        WholphinDispatchers.reset()
    }

    private fun TestScope.openPage(): View {
        val model =
            PlaylistViewModel(
                context = activity,
                api = api,
                navigationManager = navigation,
                mediaManagementService = mockk(relaxed = true),
                backdropService = mockk(relaxed = true),
                serverRepository = server,
                libraryDisplayInfoCache =
                    LibraryDisplayInfoCache(
                        mockk { coEvery { getItem(any<Int>(), any<String>()) } returns null },
                        CoroutineScope(dispatcher),
                    ),
                favoriteWatchManager = mockk(),
                serverReportService = mockk(),
                filterOptionCache = mockk(),
                playlistCreator = mockk(),
                itemId = playlist.id,
            ).also { store.put("playlist", it) }
        advanceUntilIdle()
        val page = PlaylistDetailsFragment()
        activity.show(
            page,
            Destination.MediaItem(playlist.id, BaseItemKind.PLAYLIST),
            mapOf(
                "viewModel\$delegate" to lazyOf(model),
                "errorViewModel\$delegate" to lazyOf<Any>(mockk()),
                "playlistViewModel\$delegate" to lazyOf<Any>(mockk()),
                "navigationManager" to navigation,
            ),
        )
        advanceUntilIdle()
        activity.settle()
        return page.requireView()
    }

    /** The videos the player's queue holds for the one page a press opened */
    private suspend fun queue(): List<String?> {
        val destination = opened.single() as Destination.PlaybackList
        val result =
            PlaylistCreator(activity, api, server).createFrom(
                item = playlist,
                startIndex = destination.startIndex ?: 0,
                startItemId = destination.startItemId,
                sortAndDirection = destination.sortAndDirection,
                shuffled = destination.shuffle,
                recursive = destination.recursive,
                filter = destination.filter,
            )
        return (result as PlaylistCreationResult.Success).playlist.items.map { it.item.name }
    }

    private fun View.press(label: String) {
        var target = requireNotNull(shown(label)) { "No $label on the page" }
        while (!target.isClickable) target = target.parent as View
        target.performClick()
    }

    @Test
    fun `Play above the list plays its videos from the first`() =
        runTest(dispatcher) {
            openPage().press(activity.getString(R.string.play))
            advanceUntilIdle()
            assertEquals(listOf("First", "Second"), queue())
        }

    @Test
    fun `OK on a video plays from that video`() =
        runTest(dispatcher) {
            openPage().press("Second")
            advanceUntilIdle()
            assertEquals(listOf("Second"), queue())
        }

    @Test
    fun `Shuffle plays each video once`() =
        runTest(dispatcher) {
            openPage().press(activity.getString(R.string.shuffle))
            advanceUntilIdle()
            assertEquals(listOf("Second", "First"), queue())
        }
}
