package com.github.damontecres.wholphin.services.tvprovider

import android.app.Application
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.tvprovider.media.tv.TvContractCompat.WatchNextPrograms
import androidx.work.Data
import androidx.work.WorkerParameters
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.LatestNextUpService
import com.github.damontecres.wholphin.test.currentUser
import com.github.damontecres.wholphin.test.movie
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Date
import java.util.TimeZone
import java.util.UUID

/** Android TV's Watch Next row orders titles by the time they were last played, in milliseconds since 1970 UTC */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [30])
class WatchNextTimeTest {
    private val zone = TimeZone.getDefault()
    private val serverId = UUID.randomUUID()
    private val userId = UUID.randomUUID()

    @Before
    fun setUp() = TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))

    @After
    fun tearDown() = TimeZone.setDefault(zone)

    /** The time the worker gives Android for a title with this last played date from the server */
    private fun sentTime(lastPlayed: String?): Long {
        val sent = slot<Array<ContentValues>>()
        runTest {
            val id = UUID.randomUUID()
            val date = lastPlayed?.let { "\"LastPlayedDate\":\"$it\"," }.orEmpty()
            val userData =
                Json.decodeFromString<UserItemDataDto>(
                    "{$date\"PlaybackPositionTicks\":1,\"PlayCount\":1,\"IsFavorite\":false,\"Played\":false,\"Key\":\"k\",\"ItemId\":\"$id\"}",
                )
            val items = listOf(BaseItem(movie(id = id).copy(userData = userData)))
            val resolver =
                mockk<ContentResolver>(relaxed = true) {
                    every { query(any(), any(), any(), any(), any()) } returns null
                    every { bulkInsert(WatchNextPrograms.CONTENT_URI, capture(sent)) } returns 1
                }
            val context = mockk<Context>(relaxed = true) { every { contentResolver } returns resolver }
            val parameters =
                mockk<WorkerParameters>(relaxed = true) {
                    every { inputData } returns
                        Data
                            .Builder()
                            .putString(TvProviderWorker.PARAM_SERVER_ID, serverId.toString())
                            .putString(TvProviderWorker.PARAM_USER_ID, userId.toString())
                            .build()
                }
            TvProviderWorker(
                context,
                parameters,
                mockk<ServerRepository>(relaxed = true) {
                    every { current } returns MutableStateFlow(currentUser(serverId, userId))
                    every { sessionEpoch } returns MutableStateFlow(0L)
                },
                mockk<DataStore<AppPreferences>> { every { data } returns flowOf(AppPreferences.getDefaultInstance()) },
                mockk(relaxed = true),
                mockk<LatestNextUpService> {
                    coEvery { getResume(any(), any(), any()) } returns items
                    coEvery { getNextUp(any(), any(), any(), any(), any()) } returns emptyList()
                    coEvery { buildCombined(any(), any()) } returns items
                },
                mockk(relaxed = true) {
                    every { getItemImageUrl(any<BaseItem>(), any<ImageType>()) } returns "http://localhost:8096/image"
                },
                mockk { coEvery { isProtected() } returns false },
            ).doWork()
        }
        return sent.captured.single().getAsLong(WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS)
    }

    @Test
    fun `the last played date is sent in milliseconds`() {
        assertEquals(1_767_225_600_000, sentTime("2026-01-01T00:00:00.0000000Z"))
    }

    @Test
    fun `a title without a last played date counts as played now`() {
        val before = Date().time
        val sent = sentTime(null)
        val after = Date().time
        assertTrue("$sent is not in $before..$after", sent in before..after)
    }
}
