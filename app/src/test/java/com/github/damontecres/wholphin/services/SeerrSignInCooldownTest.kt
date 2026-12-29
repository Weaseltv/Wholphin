package com.github.damontecres.wholphin.services

import android.app.Application
import com.github.damontecres.wholphin.api.seerr.SeerrQuickConnectException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [34])
class SeerrSignInCooldownTest {
    private fun freshGate() = SeerrSignInCooldown(RuntimeEnvironment.getApplication())

    @Test
    fun `throttle survives recreating the client and switching profiles on the same server`() =
        runBlocking {
            val gate = freshGate()
            assertTrue(gate.begin(1, 7))
            gate.finish(1, 7, SeerrQuickConnectException("busy", 429, "300"))

            assertFalse(freshGate().begin(1, 7))
            assertFalse(freshGate().begin(1, 8))
            assertTrue(freshGate().waitEndsAt(1, 8)!! > System.currentTimeMillis() + 290_000L)
            assertTrue(freshGate().begin(2, 7))
        }

    @Test
    fun `a refusal follows only the affected account across switches`() =
        runBlocking {
            val gate = freshGate()
            assertTrue(gate.begin(1, 7))
            gate.finish(1, 7, SeerrQuickConnectException("refused", 403))

            val next = freshGate()
            assertTrue(next.begin(1, 8))
            next.finish(1, 8, null)
            assertFalse(freshGate().begin(1, 7))
            assertTrue(freshGate().begin(1, 8))
        }

    @Test
    fun `a stopped sign-in leaves only a few seconds`() =
        runBlocking {
            val gate = freshGate()
            assertTrue(gate.begin(1, 7))
            val before = System.currentTimeMillis()
            gate.cancelled(1, 7)
            val after = System.currentTimeMillis()
            assertFalse(freshGate().begin(1, 7))
            val deadline = requireNotNull(freshGate().waitEndsAt(1, 7))
            assertTrue(deadline in (before + 15_000L)..(after + 15_000L))
        }

    @Test
    fun `interruption leaves a short pause and successful login clears it`() =
        runBlocking {
            val gate = freshGate()
            assertTrue(gate.begin(1, 7))
            assertFalse(freshGate().begin(1, 7))
            assertNotNull(freshGate().waitEndsAt(1, 7))
            gate.finish(1, 7, null)
            assertNull(freshGate().waitEndsAt(1, 7))
            assertTrue(freshGate().begin(1, 7))
        }
}
