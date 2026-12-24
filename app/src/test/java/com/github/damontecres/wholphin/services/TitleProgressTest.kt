package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.api.seerr.SeerrApiClient
import com.github.damontecres.wholphin.data.model.SeerrAvailability
import com.github.damontecres.wholphin.data.model.TitleKey
import com.github.damontecres.wholphin.data.model.monitoredTitle
import com.github.damontecres.wholphin.ui.discover.status
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.LocalDate
import java.util.concurrent.ConcurrentLinkedQueue

class TitleProgressTest {
    private val movie = TitleKey("movie", 1342114)
    private val json = """{"type":"movie","tmdbId":1342114,"tracked":true,"stage":"waiting","detail":"no_release_found_yet"}"""
    private val root = "https://requests.example.test/".toHttpUrl()
    private val calls = ConcurrentLinkedQueue<Request>()
    private var now = 0L
    private var authIssues = 0
    private var code = 200
    private var body = json
    private val http =
        OkHttpClient
            .Builder()
            .addInterceptor { chain ->
                calls.add(chain.request())
                if (code == 0) throw IOException("Offline")
                Response
                    .Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("test")
                    .header("Retry-After", "120")
                    .body(body.toResponseBody())
                    .build()
            }.build()
    private val client = SeerrApiClient(root.toString(), null, http)
    private val reader = TitleProgressReader(root, client.progressSnapshotClient) { now }

    private suspend fun read(
        keys: Set<TitleKey> = setOf(movie),
        detail: Boolean = true,
    ) = reader.read(keys, detail) { authIssues++ }

    @Test
    fun thirtyProcessingResultsUseOneBatchAndReturningWithinMinuteUsesNone() =
        runBlocking {
            val results = (1..30).mapNotNull { monitoredTitle("movie", it, SeerrAvailability.PROCESSING) }.toSet()
            body = """{"titles":[]}"""
            read(results, detail = false)
            val url = calls.single().url
            assertEquals("/progress/v1/titles", url.encodedPath)
            assertEquals((1..30).joinToString(","), url.queryParameter("movie"))
            assertNull(url.queryParameter("tv"))
            now = 59_999
            read(results.reversed().toSet(), detail = false)
            assertEquals(1, calls.size)
            now++
            read(results, detail = false)
            assertEquals(2, calls.size)
        }

    @Test
    fun batchesAreBoundedAndOnlySendMisses() =
        runBlocking {
            val tv = TitleKey("tv", movie.id)
            body = """{"titles":[{"type":"tv","tmdbId":1342114,"tracked":true,"stage":"paused"},$json]}"""
            val result = read(setOf(movie, tv), false)
            assertEquals("Download paused", result[tv]?.status()?.badge)
            assertEquals("No release yet", result[movie]?.status()?.badge)
            assertEquals("1342114", calls.single().url.queryParameter("tv"))
            read(setOf(movie, tv) + (1..41).map { TitleKey("movie", it) }, false)
            assertEquals(
                listOf(2, 40, 1),
                calls.map { call ->
                    call.url.queryParameterNames.sumOf {
                        call.url
                            .queryParameter(it)!!
                            .split(',')
                            .size
                    }
                },
            )
            body = json
            assertEquals("Already requested · No release yet", read()[movie]?.status()?.button)
            assertEquals("/progress/v1/title/movie/1342114", calls.last().url.encodedPath)
        }

    @Test
    fun shortenedUnorderedBatchMatchesByTypeAndIdAndRetriesMissingAfterExpiry() =
        runBlocking {
            val missing = TitleKey("movie", 290825)
            val series = TitleKey("tv", 290825)
            val screen = setOf(movie, missing, series)
            body = """{"titles":[
            {"type":"tv","tmdbId":290825,"tracked":true,"stage":"waiting",
             "detail":"not_released_yet","releaseDate":"2027-01-06"},
            $json
        ]}"""
            val results = read(screen, detail = false)
            assertEquals("No release yet", results[movie]?.status()?.badge)
            assertNull(results[missing])
            assertEquals("Already requested · Premieres Jan 6, 2027", results[series]?.status(LocalDate.of(2026, 12, 24))?.button)
            assertEquals("2027-01-06", results[series]?.releaseDate)
            now = 59_999
            assertEquals(results, read(screen, detail = false))
            assertEquals(1, calls.size)
            now++
            body = """{"titles":[{"type":"movie","tmdbId":290825,"tracked":true,"stage":"downloading"}]}"""
            val refreshed = read(screen, detail = false)
            assertEquals("Downloading", refreshed[missing]?.status()?.badge)
            assertNull(refreshed[series])
            assertEquals(2, calls.size)
        }

    @Test
    fun overlappingPagesShareOneReadAndAnEmptySelectionDoesNothing() =
        runBlocking {
            body = """{"titles":[$json]}"""
            read(emptySet(), detail = false)
            assertTrue(calls.isEmpty())
            val first = async { read(detail = false) }
            val second = async { read(detail = false) }
            assertEquals(first.await(), second.await())
            assertEquals(1, calls.size)
        }

    @Test
    fun missingBatchRouteFallsBackAndIsCached() =
        runBlocking {
            code = 404
            repeat(2) { assertTrue(read(detail = false).isEmpty()) }
            assertEquals(1, calls.size)
            assertEquals(0, authIssues)
        }

    @Test
    fun fallbackForUnavailableUnsupportedAndMismatchedResults() =
        runBlocking {
            for (error in listOf(404, 0)) {
                code = error
                assertTrue(read().isEmpty())
            }
            code = 200
            for (value in listOf("bad json", json.replace("true", "false"), json.replace("movie", "tv"))) {
                body = value
                assertTrue(read().isEmpty())
            }
            assertEquals(0, authIssues)
        }

    @Test
    fun unavailableRespectsRetryAfterAcrossBothRoutesWithoutSigningOut() =
        runBlocking {
            code = 503
            assertTrue(read().isEmpty())
            code = 200
            now = 60_000
            assertTrue(read().isEmpty())
            assertTrue(read(setOf(TitleKey("tv", 1)), false).isEmpty())
            assertEquals(1, calls.size)
            assertEquals(0, authIssues)
            now = 120_000
            assertEquals("No release yet", read()[movie]?.status()?.badge)
        }

    @Test
    fun unauthorizedUsesExistingSessionProbe() =
        runBlocking {
            code = 401
            assertTrue(read().isEmpty())
            assertEquals(1, authIssues)
        }
}
