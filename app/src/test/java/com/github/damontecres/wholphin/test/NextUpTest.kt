package com.github.damontecres.wholphin.test

import com.github.damontecres.wholphin.preferences.AppPreference
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.LatestNextUpService
import com.github.damontecres.wholphin.services.mockQueryResult
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.tvShowsApi
import org.jellyfin.sdk.api.operations.TvShowsApi
import org.jellyfin.sdk.model.UUID
import org.jellyfin.sdk.model.api.request.GetNextUpRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class NextUpTest {
    @Test
    fun `the history cutoff is independent of the row limit`() =
        runTest {
            val requests = mutableListOf<GetNextUpRequest>()
            val shows = mockk<TvShowsApi>()
            val api = mockk<ApiClient>()
            every { api.tvShowsApi } returns shows
            coEvery { shows.getNextUp(capture(requests)) } returns mockQueryResult()
            val service = LatestNextUpService(api, mockk(), mockk())
            val userId = UUID.randomUUID()

            suspend fun load(days: Int) =
                service.getNextUp(
                    userId = userId,
                    limit = 10,
                    enableRewatching = true,
                    enableResumable = true,
                    maxDays = days,
                    removals = CompletableDeferred(emptyMap()),
                )

            val earliest = LocalDateTime.now().minusDays(30)
            load(30)
            val latest = LocalDateTime.now().minusDays(30)
            assertTrue(requireNotNull(requests.single().nextUpDateCutoff) in earliest..latest)

            load(-1)
            assertEquals(listOf(10, 10), requests.map { it.limit })
            assertNull(requests.last().nextUpDateCutoff)
        }

    @Test
    fun `history choices store days and round trip the unlimited option`() {
        val setting = AppPreference.MaxDaysNextUp
        val last = AppPreference.MaxDaysNextUpOptions.lastIndex.toLong()
        for ((index, days) in listOf(0L to 7, 3L to 60, last to 365, last + 1 to -1)) {
            val saved = setting.setter(AppPreferences.getDefaultInstance(), index)
            assertEquals("index $index", days, saved.homePagePreferences.maxDaysNextUp)
            assertEquals("days $days", index, setting.getter(saved))
        }
    }
}
