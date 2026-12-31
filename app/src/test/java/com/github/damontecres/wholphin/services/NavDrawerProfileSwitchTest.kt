package com.github.damontecres.wholphin.services

import android.content.Context
import android.content.SharedPreferences
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.CurrentUser
import com.github.damontecres.wholphin.data.JellyfinServerDao
import com.github.damontecres.wholphin.data.ServerPreferencesDao
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinServer
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.kids.FakePreferencesDataStore
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.kids.KidProtectionStore
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.ui.components.baseItemKinds
import com.github.damontecres.wholphin.ui.nav.ServerNavDrawerItem
import com.github.damontecres.wholphin.ui.successResponse
import com.github.damontecres.wholphin.ui.toServerString
import com.github.damontecres.wholphin.util.CoroutineContextApiClient
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.Jellyfin
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.HttpClientOptions
import org.jellyfin.sdk.api.client.HttpMethod
import org.jellyfin.sdk.api.client.RawResponse
import org.jellyfin.sdk.api.client.extensions.systemApi
import org.jellyfin.sdk.api.client.extensions.userApi
import org.jellyfin.sdk.api.sockets.SocketApi
import org.jellyfin.sdk.model.ClientInfo
import org.jellyfin.sdk.model.DeviceInfo
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.PublicSystemInfo
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.api.UserPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

/**
 * The menu after a profile is chosen, with the real API client and kid content guard, so a library read that outlives
 * its session epoch is dropped as it is in the app. Requests never connects unless a test says so.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NavDrawerProfileSwitchTest {
    private val dispatcher = StandardTestDispatcher()
    private val server = JellyfinServer(UUID.randomUUID(), "test server", "http://localhost:8096", "10.11.11")
    private val parent = profile(1, "Parent", PolicyState.ADULT, null)
    private val kid = profile(2, "Kid", PolicyState.KID, 10)
    private val requestsActive = MutableStateFlow(false)
    private val media = MediaServer()

    private fun profile(
        rowId: Int,
        name: String,
        state: PolicyState,
        rating: Int?,
    ) = JellyfinUser(
        rowId = rowId,
        id = UUID.randomUUID(),
        name = name,
        serverId = server.id,
        accessToken = "$name token",
        policyState = state,
        maxParentalRating = rating,
    )

    private fun dto(user: JellyfinUser) =
        UserDto(
            id = user.id,
            name = user.name,
            hasPassword = true,
            hasConfiguredPassword = true,
            hasConfiguredEasyPassword = false,
            policy = mockk<UserPolicy> { every { maxParentalRating } returns user.maxParentalRating },
        )

    /** Lists one library for each profile, named after it, [RESPONSE_MS] after it was asked */
    private inner class MediaServer(
        private val token: String? = null,
        /** Which profile's libraries were asked for with which credentials, in order */
        val libraryReads: MutableList<Pair<String?, String>> = mutableListOf(),
    ) : ApiClient() {
        override val baseUrl = server.url
        override val accessToken get() = token
        override val clientInfo = ClientInfo("test", "1")
        override val deviceInfo = DeviceInfo("device", "TV")
        override val httpClientOptions = HttpClientOptions()
        override val webSocket: SocketApi get() = throw UnsupportedOperationException()

        override fun update(
            baseUrl: String?,
            accessToken: String?,
            clientInfo: ClientInfo,
            deviceInfo: DeviceInfo,
        ) = Unit

        override suspend fun request(
            method: HttpMethod,
            pathTemplate: String,
            pathParameters: Map<String, Any?>,
            queryParameters: Map<String, Any?>,
            requestBody: Any?,
        ): RawResponse {
            check(pathTemplate == "/UserViews") { "Unexpected request $pathTemplate" }
            val owner = listOf(parent, kid).single { it.id == queryParameters["userId"] }
            libraryReads += token to owner.name!!
            delay(RESPONSE_MS)
            val library =
                """{"Id":"${owner.id.toServerString()}","Name":"${owner.name} movies","Type":"CollectionFolder","CollectionType":"movies"}"""
            return RawResponse(
                """{"Items":[$library],"TotalRecordCount":1,"StartIndex":0}""".encodeToByteArray(),
                200,
                mapOf("content-type" to listOf("application/json")),
            )
        }
    }

    /** The app's shared client: every request is pinned to the credentials of the moment it starts */
    private fun client(repository: () -> ServerRepository) =
        CoroutineContextApiClient(media, dispatcher, KidContentGuard({ repository() }, mockk(), mockk())) {
            MediaServer(it.accessToken, media.libraryReads)
        }

    private fun TestScope.menu(
        api: ApiClient,
        repository: ServerRepository,
    ): NavDrawerService {
        val migrations = mockk<SharedPreferences> { every { getBoolean(any(), any()) } returns true }
        return NavDrawerService(
            mockk<Context>(relaxed = true) { every { getSharedPreferences(any<String>(), any()) } returns migrations },
            // As in the app, one failed read doesn't end the scope
            CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job)),
            api,
            repository,
            mockk<ServerPreferencesDao> { coEvery { getNavDrawerPinnedItems(any<JellyfinUser>()) } returns emptyList() },
            mockk<SeerrServerRepository> { every { active } returns requestsActive },
            mockk<MediaManagementService> { every { deletedItemFlow } returns MutableSharedFlow() },
        ).also { runCurrent() }
    }

    private fun NavDrawerService.libraries() = state.value.allLibraries.map { it.name }

    @Before
    fun setUp() {
        assumeTrue(BuildConfig.KID_PROFILES_ENABLED)
        WholphinDispatchers.configure(dispatcher)
    }

    @After
    fun tearDown() = WholphinDispatchers.reset()

    @Test
    fun `the menu gets the libraries of a chosen profile when the session epoch goes up during the first read`() =
        runTest(dispatcher) {
            val scoped = mockk<ApiClient>()
            every { scoped.userApi } returns mockk { coEvery { getCurrentUser() } returns successResponse(dto(parent)) }
            every { scoped.systemApi } returns
                mockk {
                    coEvery { getPublicSystemInfo() } returns
                        successResponse(
                            PublicSystemInfo(id = server.id.toServerString(), serverName = server.name, version = server.version),
                        )
                }
            val dao =
                mockk<JellyfinServerDao>(relaxed = true) {
                    every { addOrUpdateUser(any()) } answers { firstArg() }
                    every { getUser(server.id, parent.id) } returns parent
                    every { getUserFlow(server.id, parent.id) } returns emptyFlow()
                }
            lateinit var repository: ServerRepository
            val api = client { repository }
            repository =
                ServerRepository(
                    mockk(relaxed = true),
                    mockk<Jellyfin> { every { createApi(any(), any(), any(), any(), any()) } returns scoped },
                    dao,
                    api,
                    mockk { coEvery { updateData(any()) } returns AppPreferences.getDefaultInstance() },
                    dispatcher,
                    KidProtectionStore(FakePreferencesDataStore()),
                )
            val menu = menu(api, repository)
            // The profile screen follows the session on Main.immediate, so it redraws inside the step that publishes the
            // profile, before the epoch goes up. The menu's own thread carries on meanwhile.
            val epochs = mutableListOf<Long>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                repository.currentUserFlow.collect {
                    if (it != null) {
                        epochs += repository.sessionEpoch.value
                        testScheduler.runCurrent()
                    }
                }
            }

            repository.changeUser(server, parent, authorize = {})
            assertEquals("the profile is out before its epoch", listOf(repository.sessionEpoch.value - 1), epochs)
            assertEquals("the first read started under the old epoch", listOf("Parent token" to "Parent"), media.libraryReads)
            advanceTimeBy(60_000)
            runCurrent()

            assertEquals(listOf("Parent movies"), menu.libraries())
            assertEquals(
                listOf("a_favorites", ServerNavDrawerItem.getId(parent.id)),
                menu.state.value.items
                    .map { it.id },
            )
            // Search only looks for the kinds of title these libraries hold
            assertTrue(
                BaseItemKind.MOVIE in
                    menu.state.value.allLibraries
                        .flatMap { it.collectionType.baseItemKinds },
            )
            assertEquals(List(2) { "Parent token" to "Parent" }, media.libraryReads)

            // Requests connecting later only adds its own entry
            requestsActive.value = true
            runCurrent()
            assertEquals(
                listOf("a_favorites", "a_discover"),
                menu.state.value.items
                    .take(2)
                    .map { it.id },
            )
            assertEquals(2, media.libraryReads.size)
        }

    /** A session the test moves step by step, so the menu can hear of the new profile late */
    private inner class Session {
        val current = MutableStateFlow<CurrentUser?>(null)
        val epoch = MutableStateFlow(0L)
        val user = MutableStateFlow<JellyfinUser?>(null)
        val userDto = MutableStateFlow<UserDto?>(null)
        val repository =
            mockk<ServerRepository> {
                every { current } returns this@Session.current
                every { sessionEpoch } returns epoch
                every { currentUserFlow } returns user
                every { currentUserDtoFlow } returns userDto
            }
        val api = client { repository }

        fun publish(new: JellyfinUser?) {
            api.update(server.url, new?.accessToken, media.clientInfo, media.deviceInfo)
            current.value = new?.let { CurrentUser(server, it) }
            epoch.value += 1
        }

        fun tellMenu() {
            userDto.value = current.value?.let { dto(it.user) }
            user.value = current.value?.user
        }
    }

    @Test
    fun `a start whose epoch is already up reads the libraries once`() =
        runTest(dispatcher) {
            val session = Session()
            val menu = menu(session.api, session.repository)
            session.publish(parent)
            session.tellMenu()
            advanceTimeBy(60_000)
            runCurrent()

            assertEquals(listOf("Parent movies"), menu.libraries())
            assertEquals(listOf("Parent token" to "Parent"), media.libraryReads)
        }

    @Test
    fun `a read for a session that ended never fills the next profile's menu and is not repeated with its credentials`() =
        runTest(dispatcher) {
            val session = Session()
            val menu = menu(session.api, session.repository)
            session.publish(parent)
            session.tellMenu()
            runCurrent()

            // The kid is signed in while the parent's libraries are on their way, and the menu hasn't heard yet
            session.publish(kid)
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(emptyList<String>(), menu.libraries())
            assertEquals(listOf("Parent token" to "Parent"), media.libraryReads)

            session.tellMenu()
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(listOf("Kid movies"), menu.libraries())
            assertEquals(listOf("Parent token" to "Parent", "Kid token" to "Kid"), media.libraryReads)
        }

    @Test
    fun `a read for a session that was signed out is not repeated`() =
        runTest(dispatcher) {
            val session = Session()
            val menu = menu(session.api, session.repository)
            session.publish(parent)
            session.tellMenu()
            runCurrent()

            session.publish(null)
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(emptyList<String>(), menu.libraries())
            assertEquals(listOf("Parent token" to "Parent"), media.libraryReads)
        }

    private companion object {
        const val RESPONSE_MS = 50L
    }
}
