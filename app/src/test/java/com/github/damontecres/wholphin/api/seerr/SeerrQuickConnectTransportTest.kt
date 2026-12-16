package com.github.damontecres.wholphin.api.seerr

import com.github.damontecres.wholphin.services.seerrQuickConnectLogin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SeerrQuickConnectTransportTest {
    private val issued = """{"code":"from-server","secret":"test-secret"}"""

    // Every request stops at this application interceptor, before DNS or a socket.
    private fun client(interceptor: Interceptor) =
        SeerrApiClient(
            "https://requests.example.test/api/v1",
            null,
            OkHttpClient.Builder().addInterceptor(interceptor).build(),
        )

    private fun Interceptor.Chain.reply(
        status: Int,
        body: ResponseBody = issued.toResponseBody(),
    ) = Response
        .Builder()
        .request(request())
        .protocol(Protocol.HTTP_1_1)
        .code(status)
        .message("test")
        .header("Retry-After", "180")
        .body(body)
        .build()

    @Test
    fun `a switch cancels the initiate body read before approval`() = cancelDuring(listOf("initiate"))

    @Test
    fun `a switch cancels authenticate before response headers`() = cancelDuring(listOf("initiate", "approve:from-server", "authenticate"))

    private fun cancelDuring(expected: List<String>) =
        runBlocking {
            val steps = ConcurrentLinkedQueue<String>()
            val stalled = CompletableDeferred<Call>()
            val release = CountDownLatch(1)
            val closed = CompletableDeferred<Unit>()
            val client =
                client { chain ->
                    val step =
                        chain
                            .request()
                            .url.pathSegments
                            .last()
                    steps.add(step)
                    if (step != expected.last()) return@client chain.reply(200)

                    fun stall() {
                        stalled.complete(chain.call())
                        if (!release.await(15, TimeUnit.SECONDS)) throw IOException("Test did not release response")
                    }
                    if (step == "authenticate") stall()
                    val source =
                        object : ForwardingSource(Buffer().writeUtf8(issued)) {
                            override fun read(
                                sink: Buffer,
                                byteCount: Long,
                            ): Long {
                                if (step == "initiate") stall()
                                return super.read(sink, byteCount)
                            }

                            override fun close() {
                                super.close()
                                closed.complete(Unit)
                            }
                        }
                    chain.reply(200, source.buffer().asResponseBody())
                }
            var failure: Throwable? = null
            val previous =
                launch(Dispatchers.IO) {
                    failure =
                        runCatching {
                            seerrQuickConnectLogin(client) { code ->
                                steps.add("approve:$code")
                                true
                            }
                        }.exceptionOrNull()
                }
            try {
                withTimeout(5_000) {
                    val call = stalled.await()
                    previous.cancelAndJoin()
                    assertTrue(call.isCanceled())
                    assertTrue(failure is CancellationException)
                }
            } finally {
                release.countDown()
            }
            withTimeout(5_000) { closed.await() }
            assertEquals(expected, steps.toList())
        }

    @Test
    fun `refusal and throttling retain the customer message and retry metadata`() {
        val disabled =
            assertThrows(SeerrQuickConnectException::class.java) {
                runBlocking { client { it.reply(403) }.quickConnectInitiate() }
            }
        assertEquals("Quick Connect is not enabled on the media server.", disabled.message)
        assertEquals(403, disabled.statusCode)
        assertEquals("180", disabled.retryAfter)

        val throttled =
            assertThrows(SeerrQuickConnectException::class.java) {
                runBlocking { client { it.reply(429) }.quickConnectAuthenticate("test-secret") }
            }
        assertEquals("Quick Connect sign-in was rejected (HTTP 429).", throttled.message)
        assertEquals(429, throttled.statusCode)
        assertEquals("180", throttled.retryAfter)
    }

    @Test
    fun `transport errors still reach the caller as IO failures`() {
        val offline =
            assertThrows(IOException::class.java) {
                runBlocking { client { throw IOException("Offline") }.quickConnectInitiate() }
            }
        assertEquals("Offline", offline.message)
    }
}
