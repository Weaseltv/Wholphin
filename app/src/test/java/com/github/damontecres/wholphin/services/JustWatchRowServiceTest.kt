package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.data.model.JustWatchHomeList
import com.github.damontecres.wholphin.test.movie
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.DisplayPreferencesDto
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.UUID

class JustWatchRowServiceTest {
    private val api = mockk<ApiClient>()
    private val preferences = mockk<DisplayPreferencesService>()
    private val service = JustWatchRowService(api, preferences)
    private val userId = UUID.randomUUID()

    @Before
    fun setUp() = mockkObject(GetItemsRequestHandler)

    @After
    fun tearDown() = unmockkObject(GetItemsRequestHandler)

    @Test
    fun `a failed request takes down only the rows that need its titles`() =
        runBlocking {
            // One request's worth each, so the two rows are read by different requests
            val movies = List(50) { UUID.randomUUID() }
            val shows = List(50) { UUID.randomUUID() }
            var showsFail = true
            coEvery { preferences.getDisplayPreferences(any(), any(), any()) } returns
                mockk<DisplayPreferencesDto> {
                    every { customPrefs } returns
                        mapOf("trending_movies" to movies.joinToString(","), "trending_shows" to shows.joinToString(","))
                }
            coEvery { GetItemsRequestHandler.execute(api, any()) } coAnswers {
                val ids = secondArg<GetItemsRequest>().ids.orEmpty()
                if (showsFail && ids.any { it in shows }) throw IOException("connection reset")
                // The server's own order
                mockQueryResult(ids.reversed().map { movie(id = it) })
            }

            assertEquals(movies.take(25), service.items(userId, JustWatchHomeList.TRENDING_MOVIES).map { it.id })
            assertTrue(runCatching { service.items(userId, JustWatchHomeList.TRENDING_SHOWS) }.exceptionOrNull() is IOException)

            // Not kept: the next load asks again
            showsFail = false
            assertEquals(shows.take(25), service.items(userId, JustWatchHomeList.TRENDING_SHOWS).map { it.id })
        }

    @Test
    fun `a streaming page keeps its built-in lists when the server's codes can't be read`() =
        runBlocking {
            coEvery { preferences.getDisplayPreferences(any(), any(), any()) } throws IOException("connection reset")

            assertEquals(
                StreamingCollections.justWatch("Showtime"),
                service.serviceLists(userId, UUID.randomUUID(), "Showtime"),
            )
        }
}
