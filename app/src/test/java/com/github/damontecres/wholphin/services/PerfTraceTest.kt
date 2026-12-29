package com.github.damontecres.wholphin.services

import android.app.Application
import com.github.damontecres.wholphin.BuildConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class PerfTraceTest {
    private fun request(path: String) = Request.Builder().url("https://example.invalid/$path").build()

    @After
    fun stopTracing() = PerfTrace.stopAlpha()

    @Test
    fun filterTimingWaitsForTheChosenGridEvenWhenTheFirstMovieIsUnchanged() {
        assumeTrue(BuildConfig.BUILD_TYPE != "release")
        PerfTrace.processLaunch()
        PerfTrace.startAlpha()
        PerfTrace.begin("benchmark_filter_1", expectedStreamingCount = 1737)
        val movies = requireNotNull(PerfTrace.token())
        assertNull(PerfTrace.streamingToken(2296))
        assertEquals(movies, PerfTrace.streamingToken(1737))
        PerfTrace.begin("benchmark_filter_2", expectedStreamingCount = 559)
        assertNull(PerfTrace.streamingToken(1737))
        assertNotEquals(movies, requireNotNull(PerfTrace.streamingToken(559)))
        PerfTrace.begin("navigate")
        assertEquals(PerfTrace.token(), PerfTrace.streamingToken(2296))
    }

    @Test
    fun labelsDoNotIncludePathsIdentifiersOrSearchTerms() {
        assertEquals("requests_login", PerfTrace.requestKind(request("api/v1/auth/jellyfin/quickconnect/initiate")))
        assertEquals("profile_login", PerfTrace.requestKind(request("QuickConnect/Initiate")))
        assertEquals("tagged_id", PerfTrace.requestKind(request("Items?Ids=sample&Tags=service")))
        assertEquals("count", PerfTrace.requestKind(request("Items?ParentId=example&Limit=1&EnableImages=false")))
        assertEquals("term", PerfTrace.requestKind(request("Items?SearchTerm=sample")))
        assertEquals("details", PerfTrace.requestKind(request("Users/example/Items/sample")))
        assertNull(PerfTrace.requestKind(request("some/unrelated/path")))
    }

    @Test
    fun requestsAndLateCallbacksStayWithTheActionThatStartedThem() {
        assumeTrue(BuildConfig.BUILD_TYPE == "debug")
        ShadowLog.clear()
        PerfTrace.processLaunch()
        val original = requireNotNull(PerfTrace.token())
        val client = OkHttpClient.Builder().also(PerfTrace::configure).build()
        // Drive the same listener callbacks without executing a network call.
        val call = client.newCall(request("Items?SearchTerm=unlogged"))
        val listener = client.eventListenerFactory.create(call)
        listener.callStart(call)
        listener.responseBodyEnd(call, 150)
        PerfTrace.stage("first_result", original)
        PerfTrace.begin("navigation")
        val next = requireNotNull(PerfTrace.token())
        assertNotEquals(original, next)
        listener.canceled(call)
        listener.responseBodyEnd(call, 20)
        PerfTrace.stage("late_result", original)
        PerfTrace.stage("invalid argument")
        PerfTrace.begin("another/invalid")
        PerfTrace.stage("second_result", next)
        assertEquals(next, PerfTrace.token())
        val events = ShadowLog.getLogsForTag("WPPerf").map { it.msg }
        assertTrue(events.single { "event=first_result " in it }.contains("requests=1 bytes=150 cancelled=0"))
        assertTrue(events.single { "event=second_result " in it }.contains("requests=0 bytes=0 cancelled=0"))
        assertFalse(events.any { "late_result" in it || "invalid" in it || "unlogged" in it })
    }
}
