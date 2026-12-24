package com.github.damontecres.wholphin.ui.components

import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinServer
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.services.ImageUrlService
import com.github.damontecres.wholphin.services.NavDrawerItemState
import com.github.damontecres.wholphin.services.NavDrawerService
import com.github.damontecres.wholphin.ui.main.settings.Library
import com.github.damontecres.wholphin.ui.successQueryResult
import com.github.damontecres.wholphin.util.DataLoadingState
import com.github.damontecres.wholphin.util.GetGenresRequestHandler
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import com.github.damontecres.wholphin.util.GetStudiosRequestHandler
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.UserDto
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

/** The Genres and Studios tabs show what they remember at once and then look for new names in the background */
@OptIn(ExperimentalCoroutinesApi::class)
class GenreStudioRefreshTest {
    private val dispatcher = StandardTestDispatcher()
    private val api = mockk<ApiClient>(relaxed = true)
    private val images = mockk<ImageUrlService>(relaxed = true)
    private val repository = mockk<ServerRepository>()
    private val drawer = mockk<NavDrawerService>()
    private val guard = mockk<KidContentGuard>()
    private val server = JellyfinServer(UUID.randomUUID(), "test", "https://media.example", null)
    private val member = JellyfinUser(1, UUID.randomUUID(), "test", server.id, "test", policyState = PolicyState.ADULT)
    private val libraryId = UUID.randomUUID()
    private val action = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.GENRE, name = "Action")
    private val western = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.GENRE, name = "Western")
    private val later get() = System.currentTimeMillis() + 31_000L

    @Before
    fun setup() {
        WholphinDispatchers.configure(dispatcher)
        val dto = mockk<UserDto> { every { id } returns member.id }
        every { repository.currentUserDto } returns dto
        every { repository.currentUser } returns member
        every { repository.currentServer } returns server
        every { repository.sessionEpoch } returns MutableStateFlow(1L)
        every { drawer.state } returns
            MutableStateFlow(
                NavDrawerItemState(
                    allLibraries = listOf(Library(libraryId, "TV Shows", BaseItemKind.COLLECTION_FOLDER, CollectionType.TVSHOWS)),
                ),
            )
        coEvery { guard.currentPolicy() } returns null
        mockkObject(GetGenresRequestHandler, GetStudiosRequestHandler, GetItemsRequestHandler)
        coEvery { GetGenresRequestHandler.execute(api, any()) } returns successQueryResult(listOf(action))
        coEvery { GetStudiosRequestHandler.execute(api, any()) } returns successQueryResult(listOf(action))
        coEvery { GetItemsRequestHandler.execute(api, any()) } returns
            successQueryResult(listOf(BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.SERIES)))
        every {
            images.getItemImageUrl(
                itemId = any(),
                itemType = any(),
                seriesId = any(),
                useSeriesForPrimary = any(),
                imageType = any(),
                imageTags = any(),
                backdropTags = any(),
                fillWidth = any(),
            )
        } returns "https://media.example/picture"
    }

    @After
    fun cleanup() {
        unmockkObject(GetGenresRequestHandler, GetStudiosRequestHandler, GetItemsRequestHandler)
        WholphinDispatchers.reset()
    }

    private fun genres() = GenreViewModel(api, images, repository, drawer, guard, mockk(), libraryId, listOf(BaseItemKind.SERIES))

    private fun studios() = StudioViewModel(api, images, repository, drawer, guard, mockk(), libraryId, listOf(BaseItemKind.SERIES))

    private fun names(state: GenreGridState) = state.genres.map { it.name }

    private fun names(state: StudioGridState) = state.studios.map { it.name }

    @Test
    fun `a new genre joins the remembered ones with its picture`() =
        runTest(dispatcher) {
            genres().init(100)
            advanceUntilIdle()
            clearMocks(GetGenresRequestHandler, GetItemsRequestHandler, answers = false)
            coEvery { GetGenresRequestHandler.execute(api, any()) } returns successQueryResult(listOf(action, western))

            val reopened = genres()
            reopened.init(100)
            assertEquals(listOf("Action"), names(reopened.state.value))
            advanceUntilIdle()
            coVerify(exactly = 0) { GetGenresRequestHandler.execute(any(), any()) }

            reopened.init(100, later)
            assertTrue(reopened.state.value.item is DataLoadingState.Success)
            advanceUntilIdle()
            assertEquals(listOf("Action", "Western"), names(reopened.state.value))
            assertTrue(
                reopened.state.value.genres
                    .all { it.imageUrl == "https://media.example/picture" },
            )
            // Only the new genre's picture is looked up
            coVerify(exactly = 1) { GetItemsRequestHandler.execute(any(), any()) }

            // The server can't be reached: the genres stay
            coEvery { GetGenresRequestHandler.execute(api, any()) } throws IllegalStateException("offline")
            reopened.init(100, later)
            advanceUntilIdle()
            assertTrue(reopened.state.value.item is DataLoadingState.Success)
            assertEquals(listOf("Action", "Western"), names(reopened.state.value))
        }

    @Test
    fun `a new studio joins the remembered ones`() =
        runTest(dispatcher) {
            studios().init(100)
            advanceUntilIdle()
            coEvery { GetStudiosRequestHandler.execute(api, any()) } returns successQueryResult(listOf(action, western))

            val reopened = studios()
            reopened.init(100, later)
            assertEquals(listOf("Action"), names(reopened.state.value))
            advanceUntilIdle()
            assertEquals(listOf("Action", "Western"), names(reopened.state.value))
        }

    @Test
    fun `a kid's genres are never remembered or checked in the background`() =
        runTest(dispatcher) {
            every { repository.currentUser } returns member.copy(policyState = PolicyState.KID)
            val kid = genres()
            kid.init(100)
            advanceUntilIdle()
            kid.init(100, later)
            advanceUntilIdle()
            coVerify(exactly = 1) { GetGenresRequestHandler.execute(any(), any()) }
            val reopened = genres()
            reopened.init(100)
            assertTrue(reopened.state.value.item is DataLoadingState.Loading)
            advanceUntilIdle()
        }
}
