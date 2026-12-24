package com.github.damontecres.wholphin.services

import android.content.Context
import com.github.damontecres.wholphin.data.CurrentUser
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.test.currentUser
import com.github.damontecres.wholphin.test.episode
import com.github.damontecres.wholphin.util.GetEpisodesRequestHandler
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.time.LocalDateTime
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class DatePlayedServiceTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()
    private val api = mockk<ApiClient>()
    private val session = MutableStateFlow<CurrentUser?>(currentUser())
    private val seriesId = UUID.randomUUID()
    private val item = BaseItem(episode(seriesId = seriesId))
    private val onThisTv = LocalDateTime.of(2026, 12, 20, 20, 0)
    private val onThePhone = LocalDateTime.of(2026, 12, 23, 21, 30)

    /** What the server says now, and how often it was asked */
    private var played = onThisTv
    private var offline = false
    private var requests = 0

    @Before
    fun setUp() {
        WholphinDispatchers.configure(dispatcher)
        mockkObject(GetEpisodesRequestHandler)
        coEvery { GetEpisodesRequestHandler.execute(api, any()) } coAnswers {
            requests++
            if (offline) throw IOException("connection reset")
            mockQueryResult(
                listOf(
                    episode(seriesId = seriesId).copy(
                        userData =
                            UserItemDataDto(
                                playbackPositionTicks = 0L,
                                playCount = 1,
                                isFavorite = false,
                                lastPlayedDate = played,
                                played = true,
                                key = "",
                                itemId = UUID.randomUUID(),
                            ),
                    ),
                ),
            )
        }
    }

    @After
    fun tearDown() {
        unmockkObject(GetEpisodesRequestHandler)
        WholphinDispatchers.reset()
    }

    /** The service as a new app start makes it */
    private fun appStart() =
        DatePlayedService(
            mockk<Context> { every { cacheDir } returns folder.root },
            api,
            mockk<ServerRepository> { every { current } returns session },
            CoroutineScope(dispatcher),
        )

    private suspend fun TestScope.saveDates() {
        assertEquals(onThisTv, appStart().getLastPlayed(item))
        advanceUntilIdle()
        requests = 0
    }

    @Test
    fun `a saved date is used at once, then replaced when it was played on another device`() =
        runTest(dispatcher) {
            saveDates()
            played = onThePhone
            val service = appStart()
            assertEquals(onThisTv, service.getLastPlayed(item))
            assertEquals(0, requests)

            assertTrue(service.recheckSaved())
            assertEquals(onThePhone, service.getLastPlayed(item))
            assertEquals(1, requests)

            // Asked once per app start, and the next start has the new date
            assertFalse(service.recheckSaved())
            advanceUntilIdle()
            assertEquals(onThePhone, appStart().getLastPlayed(item))
            assertEquals(1, requests)
        }

    @Test
    fun `an unchanged date changes nothing, and one that can't be read is asked for again`() =
        runTest(dispatcher) {
            saveDates()
            val service = appStart()
            service.getLastPlayed(item)
            offline = true
            assertFalse(service.recheckSaved())
            assertEquals(onThisTv, service.getLastPlayed(item))
            offline = false
            assertFalse(service.recheckSaved())
            assertEquals(2, requests)
        }

    @Test
    fun `one profile's dates are never used for another`() =
        runTest(dispatcher) {
            val first = requireNotNull(session.value)
            val service = appStart()
            assertEquals(onThisTv, service.getLastPlayed(item))
            advanceUntilIdle()

            // The next profile asks before DatePlayedInvalidationService has seen the change
            session.value = currentUser(serverId = first.server.id)
            played = onThePhone
            assertEquals(onThePhone, service.getLastPlayed(item))
            assertFalse(service.recheckSaved())
        }
}
