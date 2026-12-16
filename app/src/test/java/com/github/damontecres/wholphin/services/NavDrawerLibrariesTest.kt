package com.github.damontecres.wholphin.services

import android.content.Context
import android.content.SharedPreferences
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.ServerPreferencesDao
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.nav.ServerNavDrawerItem
import com.github.damontecres.wholphin.ui.successQueryResult
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.userViewsApi
import org.jellyfin.sdk.api.operations.UserViewsApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.UserDto
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class NavDrawerLibrariesTest {
    @Test
    fun `UserViews stays member scoped while the menu uses the approved library order`() =
        runTest {
            assumeTrue(BuildConfig.FLAVOR == "weaselfin")
            WholphinDispatchers.configure(StandardTestDispatcher(testScheduler))
            try {
                val user = JellyfinUser(1, UUID.randomUUID(), "test member", UUID.randomUUID(), "test-token")
                val views =
                    listOf("Collections", "Movies", "Sports", "Stand Up Comedy", "TV Shows").map { name ->
                        BaseItemDto(
                            id = UUID.randomUUID(),
                            name = name,
                            type = BaseItemKind.COLLECTION_FOLDER,
                            collectionType =
                                when (name) {
                                    "Collections" -> CollectionType.BOXSETS
                                    "TV Shows" -> CollectionType.TVSHOWS
                                    else -> CollectionType.MOVIES
                                },
                        )
                    }
                val api = mockk<ApiClient>()
                val viewsApi = mockk<UserViewsApi>()
                every { api.userViewsApi } returns viewsApi
                coEvery { viewsApi.getUserViews(userId = user.id) } returns successQueryResult(views)
                val repository = mockk<ServerRepository>()
                val dto = UserDto(id = user.id, hasPassword = false, hasConfiguredPassword = false, hasConfiguredEasyPassword = false)
                val active = MutableSharedFlow<Boolean>(replay = 1)
                every { repository.currentUserFlow } returns MutableStateFlow(user)
                every { repository.currentUserDtoFlow } returns MutableStateFlow(dto)
                every { repository.sessionEpoch } returns MutableStateFlow(1L)
                val preferences = mockk<ServerPreferencesDao>()
                coEvery { preferences.getNavDrawerPinnedItems(user) } returns emptyList()
                val seerr = mockk<SeerrServerRepository>()
                every { seerr.active } returns active
                val management = mockk<MediaManagementService>()
                every { management.deletedItemFlow } returns MutableSharedFlow()
                val context = mockk<Context>(relaxed = true)
                val migrations = mockk<SharedPreferences>()
                every { context.getSharedPreferences("sidebar_palette_migrations", Context.MODE_PRIVATE) } returns migrations
                every { migrations.getBoolean(any(), false) } returns true
                val service =
                    NavDrawerService(context, backgroundScope, api, repository, preferences, seerr, management)
                val libraries = service.getAllUserLibraries(user.id)
                assertEquals(views.map { it.name }, libraries.map { it.name })
                active.emit(true)
                runCurrent()
                val menu = service.state.value.items
                assertEquals(listOf("a_favorites", "a_discover"), menu.take(2).map { it.id })
                assertEquals(
                    listOf("Collections", "Movies", "TV Shows", "Stand Up Comedy", "Sports"),
                    menu.drop(2).map { (it as ServerNavDrawerItem).name },
                )
                val collections = menu[2] as ServerNavDrawerItem
                assertEquals(CollectionType.BOXSETS, collections.type)
                assertEquals(
                    Destination.MediaItem(views.first().id, BaseItemKind.COLLECTION_FOLDER, CollectionType.BOXSETS),
                    collections.destination,
                )
                coVerify(exactly = 1) { viewsApi.getUserViews(userId = user.id) }
                active.emit(false)
                runCurrent()
                assertEquals(menu.filterNot { it.id == "a_discover" }, service.state.value.items)
                active.emit(false)
                runCurrent()
                coVerify(exactly = 2) { preferences.getNavDrawerPinnedItems(user) }
                // A deliberate menu refresh still reloads the libraries while Requests stays inactive.
                service.refresh()
                runCurrent()
                coVerify(exactly = 2) { viewsApi.getUserViews(userId = user.id) }
                coVerify(exactly = 3) { preferences.getNavDrawerPinnedItems(user) }
            } finally {
                WholphinDispatchers.reset()
            }
        }
}
