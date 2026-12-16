package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.api.seerr.SeerrQuickConnectException
import com.github.damontecres.wholphin.api.seerr.infrastructure.ClientError
import com.github.damontecres.wholphin.api.seerr.infrastructure.ClientException
import org.junit.Assert
import org.junit.Test

/**
 * The reconnect policy exists to keep the request server's fail2ban jail
 * (five 401/403s in ten minutes bans the household) from ever being tripped by
 * one TV, while still letting the app recover from an outage on its own.
 */
class SeerrReconnectPolicyTest {
    private val fail2banWindowMs = 10L * 60L * 1000L
    private val now = 1_700_000_000_000L

    @Test
    fun `a 403 from the quick connect exchange is a refusal`() {
        Assert.assertTrue(
            SeerrReconnectPolicy.isRefusal(SeerrQuickConnectException("no", 403)),
        )
        Assert.assertTrue(
            SeerrReconnectPolicy.isRefusal(ClientException("no", 401)),
        )
    }

    @Test
    fun `a server that is down or times out is not a refusal`() {
        Assert.assertFalse(
            SeerrReconnectPolicy.isRefusal(SeerrQuickConnectException("timeout")),
        )
        Assert.assertFalse(
            SeerrReconnectPolicy.isRefusal(SeerrQuickConnectException("http", 502)),
        )
        Assert.assertFalse(SeerrReconnectPolicy.isRefusal(RuntimeException("x")))
    }

    @Test
    fun `first attempt is allowed and a backwards clock cannot block forever`() {
        Assert.assertTrue(SeerrReconnectPolicy.mayRetry(0, now))
        Assert.assertTrue(SeerrReconnectPolicy.mayRetry(now + SeerrReconnectPolicy.MAX_COOLDOWN_MS + 1, now))
    }

    @Test
    fun `deadlines survive a cold start and expire at the boundary`() {
        for ((failure, delay) in listOf(
            SeerrQuickConnectException("no", 403) to SeerrReconnectPolicy.REFUSAL_COOLDOWN_MS,
            ClientException("no", 401) to SeerrReconnectPolicy.REFUSAL_COOLDOWN_MS,
            SeerrQuickConnectException("busy", 429) to SeerrReconnectPolicy.THROTTLE_COOLDOWN_MS,
            SeerrQuickConnectException("offline") to SeerrReconnectPolicy.FAILURE_COOLDOWN_MS,
        )) {
            val saved = SeerrReconnectPolicy.retryAt(failure, now)
            Assert.assertEquals(now + delay, saved)
            Assert.assertFalse(SeerrReconnectPolicy.mayRetry(saved, now + delay - 1))
            Assert.assertTrue(SeerrReconnectPolicy.mayRetry(saved, now + delay))
        }
    }

    @Test
    fun `throttle pauses all profiles for bounded retry after seconds`() {
        val throttled = SeerrQuickConnectException("busy", 429, "300")
        Assert.assertTrue(SeerrReconnectPolicy.isThrottled(throttled))
        Assert.assertFalse(SeerrReconnectPolicy.isRefusal(throttled))
        Assert.assertEquals(now + 300_000L, SeerrReconnectPolicy.retryAt(throttled, now))
        Assert.assertEquals(
            now + SeerrReconnectPolicy.MAX_COOLDOWN_MS,
            SeerrReconnectPolicy.retryAt(SeerrQuickConnectException("busy", 429, Long.MAX_VALUE.toString()), now),
        )
        for (value in listOf("bad", "-1", "0", "Sun, 06 Nov 1994 08:49:37 GMT")) {
            Assert.assertEquals(
                now + SeerrReconnectPolicy.THROTTLE_COOLDOWN_MS,
                SeerrReconnectPolicy.retryAt(SeerrQuickConnectException("busy", 429, value), now),
            )
        }
    }

    @Test
    fun `generated api errors use case insensitive HTTP date headers`() {
        val headers = mapOf("retry-after" to listOf("Tue, 14 Nov 2023 22:18:20 GMT"))
        val failure = ClientException("busy", 429, ClientError<Unit>(statusCode = 429, headers = headers))
        Assert.assertTrue(SeerrReconnectPolicy.isThrottled(failure))
        Assert.assertEquals(now + 300_000L, SeerrReconnectPolicy.retryAt(failure, now))
    }

    @Test
    fun `refusal cooldown outlasts the fail2ban window so one TV is one strike`() {
        Assert.assertTrue(SeerrReconnectPolicy.REFUSAL_COOLDOWN_MS > fail2banWindowMs)
    }
}
