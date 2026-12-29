package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.api.seerr.SeerrApiClient
import com.github.damontecres.wholphin.api.seerr.SeerrQuickConnect
import com.github.damontecres.wholphin.api.seerr.SeerrQuickConnectException
import com.github.damontecres.wholphin.api.seerr.UsersApi
import com.github.damontecres.wholphin.api.seerr.model.User
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SeerrQuickConnectLoginTest {
    private val client = mockk<SeerrApiClient>()

    private fun issueCode() {
        coEvery { client.quickConnectInitiate() } returns SeerrQuickConnect("ISSUED", "secret")
    }

    @Test
    fun `only approves its own code and uses the returned user without a second lookup`() =
        runTest {
            issueCode()
            val returned = User(id = 42, username = "member", permissions = 32)
            coEvery { client.quickConnectAuthenticate("secret") } returns returned
            val approved = mutableListOf<String>()

            val user =
                seerrQuickConnectLogin(client) { code ->
                    approved.add(code)
                    true
                }

            assertEquals(listOf("ISSUED"), approved)
            assertEquals(returned, user)
            coVerify(exactly = 0) { client.usersApi }
        }

    @Test
    fun `looks up the signed-in user when Quick Connect returns no usable account`() =
        runTest {
            issueCode()
            val account = User(id = 42, permissions = 32)
            val users = mockk<UsersApi>()
            every { client.usersApi } returns users
            coEvery { users.authMeGet() } returns account

            for (partial in listOf(null, User(id = 42), User(id = 0, permissions = 32))) {
                coEvery { client.quickConnectAuthenticate("secret") } returns partial
                assertEquals(account, seerrQuickConnectLogin(client) { true })
            }
        }

    @Test
    fun `never authenticates with a secret whose code was not approved`() {
        issueCode()
        val ex =
            assertThrows(SeerrQuickConnectException::class.java) {
                runTest { seerrQuickConnectLogin(client) { false } }
            }
        assertTrue(ex.message!!.isNotBlank())
        coVerify(exactly = 0) { client.quickConnectAuthenticate(any()) }
    }

    @Test
    fun `surfaces a clear error when quick connect is disabled server side`() {
        val message = "Quick Connect is not enabled on the media server."
        coEvery { client.quickConnectInitiate() } throws SeerrQuickConnectException(message)

        val ex =
            assertThrows(SeerrQuickConnectException::class.java) {
                runTest { seerrQuickConnectLogin(client) { true } }
            }
        assertEquals(message, ex.message)
        coVerify(exactly = 0) { client.quickConnectAuthenticate(any()) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `times out instead of hanging when the server never responds`() {
        issueCode()
        val scheduler = TestCoroutineScheduler()
        val ex =
            assertThrows(SeerrQuickConnectException::class.java) {
                runTest(scheduler) {
                    seerrQuickConnectLogin(client) {
                        delay(21_000L)
                        true
                    }
                }
            }
        assertEquals(20_000L, scheduler.currentTime)
        assertTrue(ex.message!!.contains("did not respond"))
    }

    @Test
    fun `rejects an incomplete response from the server`() {
        coEvery { client.quickConnectInitiate() } returns SeerrQuickConnect("", "")
        assertThrows(IllegalArgumentException::class.java) {
            runTest { seerrQuickConnectLogin(client) { true } }
        }
    }
}
