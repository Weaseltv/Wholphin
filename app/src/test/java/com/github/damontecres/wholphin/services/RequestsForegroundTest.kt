package com.github.damontecres.wholphin.services

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.github.damontecres.wholphin.api.seerr.RequestApi
import com.github.damontecres.wholphin.api.seerr.SeerrApiClient
import com.github.damontecres.wholphin.api.seerr.model.UserUserIdRequestsGet200Response
import com.github.damontecres.wholphin.data.ServerRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RequestsForegroundTest {
    @Test
    fun previousSignalsUseTheInitialReadAndSignalsDuringItStillRefresh() =
        runTest {
            val current = mockk<CurrentSeerr>()
            every { current.user.jellyfinUserRowId } returns 4
            every { current.server.url } returns "https://fixture.invalid"
            every { current.config.id } returns 6
            val connections = mockk<SeerrServerRepository>()
            every { connections.connection } returns MutableStateFlow(SeerrConnectionStatus.Success(current))
            val servers = mockk<ServerRepository>()
            every { servers.currentUser!!.rowId } returns 4
            val client = mockk<SeerrApiClient>()
            val requests = mockk<RequestApi>()
            every { client.requestApi } returns requests
            val service = mockk<SeerrService>()
            every { service.api } returns client
            val progress = mockk<RequestProgressRepository>()
            coEvery { progress.runForeground(any(), any(), any()) } coAnswers { awaitCancellation() }
            val store = mockk<DataStore<Preferences>>()
            every { store.data } returns flowOf(emptyPreferences())
            coEvery { store.updateData(any()) } returns emptyPreferences()

            val hold = CompletableDeferred<Unit>()
            var reads = 0
            coEvery {
                requests.requestGet(
                    take = 50,
                    skip = 0,
                    filter = RequestApi.FilterRequestGet.ALL,
                    sort = RequestApi.SortRequestGet.ADDED,
                    requestedBy = 6,
                )
            } coAnswers {
                if (++reads == 2) hold.await()
                UserUserIdRequestsGet200Response(results = emptyList())
            }
            val repository = RequestStatusRepository(progress, service, connections, servers, KeyValueService(store), backgroundScope)
            runCurrent()
            repository.refresh()
            val first = backgroundScope.launch { repository.runForeground() }
            runCurrent()
            assertTrue(repository.state.value.syncComplete)
            assertEquals(1, reads)
            first.cancelAndJoin()

            // Opening Requests while returning to the foreground still needs just one initial read.
            repository.refresh()
            val second = backgroundScope.launch { repository.runForeground() }
            runCurrent()
            assertEquals(2, reads)
            repository.refresh()
            repository.refresh()
            hold.complete(Unit)
            runCurrent()
            assertEquals(3, reads)
            advanceTimeBy(59_999)
            runCurrent()
            assertEquals(3, reads)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(4, reads)
            second.cancelAndJoin()
        }
}
