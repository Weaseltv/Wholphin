package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.api.seerr.SeerrApiClient
import com.github.damontecres.wholphin.api.seerr.SeerrQuickConnectException
import com.github.damontecres.wholphin.api.seerr.UsersApi
import com.github.damontecres.wholphin.api.seerr.model.User
import com.github.damontecres.wholphin.data.SeerrServerDao
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.SeerrAuthMethod
import com.github.damontecres.wholphin.data.model.SeerrServer
import com.github.damontecres.wholphin.data.model.SeerrServerUsers
import com.github.damontecres.wholphin.data.model.SeerrUser
import com.github.damontecres.wholphin.kids.FakeKidSessionGate
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.api.UserPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID
import javax.inject.Provider

/** One automatic Requests sign-in when the wait after a failed one ends, and never a second */
@OptIn(ExperimentalCoroutinesApi::class)
class SeerrSignInRetryTest {
    private val dispatcher = StandardTestDispatcher()
    private val adult =
        JellyfinUser(rowId = 1, id = UUID.randomUUID(), name = "adult", serverId = UUID.randomUUID(), accessToken = "a")
    private val seerrServer = SeerrServer(id = 1, url = "https://requests.example")
    private val seerrUser = SeerrUser(adult.rowId, 1, SeerrAuthMethod.API_KEY, null, null, "key")

    private val usersApi = mockk<UsersApi>()
    private val cooldown = mockk<SeerrSignInCooldown>(relaxed = true)
    private var mayBegin = true
    private var signIns = 0

    @Before
    fun setUp() {
        WholphinDispatchers.configure(dispatcher)
        coEvery { cooldown.begin(any(), any()) } answers { mayBegin }
        coEvery { cooldown.waitEndsAt(any(), any()) } answers { System.currentTimeMillis() + 60_000L }
        coEvery { usersApi.authMeGet() } answers {
            signIns++
            throw SeerrQuickConnectException("refused", 403)
        }
    }

    @After
    fun tearDown() = WholphinDispatchers.reset()

    private fun TestScope.repository(): SeerrServerRepository {
        val servers =
            mockk<ServerRepository> {
                every { currentUser } returns adult
                every { currentUserDto } returns
                    UserDto(
                        id = adult.id,
                        name = "adult",
                        hasPassword = false,
                        hasConfiguredPassword = false,
                        hasConfiguredEasyPassword = false,
                        policy = mockk<UserPolicy> { every { maxParentalRating } returns null },
                    )
            }
        val dao = mockk<SeerrServerDao>(relaxed = true)
        coEvery { dao.getUsersByJellyfinUser(adult.rowId) } returns listOf(seerrUser)
        coEvery { dao.getServer(1) } returns SeerrServerUsers(seerrServer, listOf(seerrUser))
        val client = mockk<SeerrApiClient>(relaxed = true)
        every { client.usersApi } returns usersApi
        val seerrApi = mockk<SeerrApi>(relaxed = true)
        every { seerrApi.api } returns client
        return SeerrServerRepository(
            mockk(relaxed = true),
            backgroundScope,
            seerrApi,
            dao,
            servers,
            mockk(relaxed = true),
            Provider { FakeKidSessionGate() },
            cooldown,
        )
    }

    private fun TestScope.pass(millis: Long) {
        advanceTimeBy(millis)
        runCurrent()
    }

    @Test
    fun `a refused sign-in is tried once more when its wait ends`() =
        runTest(dispatcher) {
            val repository = repository()
            backgroundScope.launch { repository.retryWhenDue() }
            assertFalse(repository.connectForUser(adult))
            assertEquals(1, signIns)
            pass(50_000)
            assertEquals(1, signIns)
            pass(15_000)
            assertEquals(2, signIns)
            // Refused again: no loop
            pass(24 * 60 * 60_000L)
            assertEquals(2, signIns)

            // Back in the app: tried at once, and one more retry
            repository.reconnectIfNeeded()
            assertEquals(3, signIns)
            pass(24 * 60 * 60_000L)
            assertEquals(4, signIns)
        }

    @Test
    fun `Requests come back by themselves after an app restart inside the wait`() =
        runTest(dispatcher) {
            coEvery { usersApi.authMeGet() } answers {
                signIns++
                User(id = 6)
            }
            mayBegin = false
            val repository = repository()
            backgroundScope.launch { repository.retryWhenDue() }
            assertFalse(repository.connectForUser(adult))
            pass(50_000)
            assertEquals(0, signIns)
            mayBegin = true
            pass(15_000)
            assertEquals(1, signIns)
            assertTrue(repository.connection.value is SeerrConnectionStatus.Success)
        }

    @Test
    fun `nothing is tried in the background or after the profile left`() =
        runTest(dispatcher) {
            val repository = repository()
            val foreground = backgroundScope.launch { repository.retryWhenDue() }
            repository.connectForUser(adult)
            pass(1_000)
            foreground.cancelAndJoin()
            pass(24 * 60 * 60_000L)
            assertEquals(1, signIns)

            repository.clear()
            backgroundScope.launch { repository.retryWhenDue() }
            pass(24 * 60 * 60_000L)
            assertEquals(1, signIns)
        }

    @Test
    fun `a cancelled sign-in leaves no wait but a failed one does`() =
        runTest(dispatcher) {
            val repository = repository()
            repository.connectForUser(adult)
            coVerify(exactly = 0) { cooldown.finish(1, adult.rowId, null) }

            coEvery { usersApi.authMeGet() } coAnswers { awaitCancellation() }
            val signIn = launch { repository.connectForUser(adult) }
            runCurrent()
            signIn.cancelAndJoin()
            coVerify(exactly = 1) { cooldown.finish(1, adult.rowId, null) }
        }
}
