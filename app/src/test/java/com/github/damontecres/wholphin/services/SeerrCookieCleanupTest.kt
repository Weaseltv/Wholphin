package com.github.damontecres.wholphin.services

import android.app.Application
import android.content.Context
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.kids.FakeKidSessionGate
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import javax.inject.Provider

/** The saved Requests cookie goes when its profile signs out, whether or not Requests ever connected */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [30])
class SeerrCookieCleanupTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val serverId = UUID.randomUUID()
    private val first = JellyfinUser(rowId = 1, id = UUID.randomUUID(), name = "first", serverId = serverId, accessToken = "a")
    private val second = JellyfinUser(rowId = 2, id = UUID.randomUUID(), name = "second", serverId = serverId, accessToken = "b")
    private var signedIn: JellyfinUser? = null

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val saved get() = context.getSharedPreferences("seerr_session_cookies", Context.MODE_PRIVATE)
    private lateinit var repository: SeerrServerRepository

    private fun key(user: JellyfinUser) = "${user.serverId}|${user.rowId}|${user.id}|https://requests.example/api/v1"

    @Before
    fun setUp() {
        WholphinDispatchers.configure(dispatcher)
        saved
            .edit()
            .putString(key(first), "cookie")
            .putString(key(second), "cookie")
            .putString(PUBLIC_SETTINGS, "{}")
            .commit()
        repository =
            SeerrServerRepository(
                context,
                CoroutineScope(dispatcher),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk<ServerRepository> { every { currentUser } answers { signedIn } },
                mockk(relaxed = true),
                Provider { FakeKidSessionGate() },
                mockk(relaxed = true),
            )
    }

    @After
    fun tearDown() = WholphinDispatchers.reset()

    private fun clearFor(user: JellyfinUser?) {
        signedIn = user
        repository.clear()
    }

    @Test
    fun `starting the app before anyone is signed in keeps the cookies`() {
        clearFor(null)
        assertEquals(setOf(key(first), key(second), PUBLIC_SETTINGS), saved.all.keys)
    }

    @Test
    fun `signing out removes the cookie although Requests never connected`() {
        clearFor(first)
        assertEquals(setOf(key(first), PUBLIC_SETTINGS), saved.all.keys)
        // The same profile again, eg a policy refresh
        clearFor(first)
        assertEquals(setOf(key(first), PUBLIC_SETTINGS), saved.all.keys)

        clearFor(null)
        assertEquals(setOf(PUBLIC_SETTINGS), saved.all.keys)
    }

    @Test
    fun `another profile keeps only its own cookie`() {
        clearFor(first)
        saved.edit().putString(key(second), "cookie").commit()
        clearFor(second)
        assertEquals(setOf(key(second), PUBLIC_SETTINGS), saved.all.keys)
    }

    private companion object {
        const val PUBLIC_SETTINGS = "pub|https://requests.example/api/v1"
    }
}
