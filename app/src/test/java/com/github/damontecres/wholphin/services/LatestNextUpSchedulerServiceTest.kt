package com.github.damontecres.wholphin.services

import androidx.appcompat.app.AppCompatActivity
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.CurrentUser
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import com.github.damontecres.wholphin.test.currentUser as profile

@OptIn(ExperimentalCoroutinesApi::class)
class LatestNextUpSchedulerServiceTest {
    @get:Rule val instantTaskExecutorRule = InstantTaskExecutorRule()
    private val testDispatcher = StandardTestDispatcher()
    private val currentUser = MutableStateFlow<CurrentUser?>(null)
    private val mockActivity = mockk<AppCompatActivity>(relaxed = true)
    private val mockServerRepository = mockk<ServerRepository>(relaxed = true)
    private val mockWorkManager = mockk<WorkManager>(relaxed = true)
    private val workManagerProvider = mockk<dagger.Lazy<WorkManager>>()
    private val lifecycleRegistry = LifecycleRegistry(mockk<LifecycleOwner>(relaxed = true))

    @Before
    fun setUp() {
        WholphinDispatchers.configure(testDispatcher)
        every { workManagerProvider.get() } returns mockWorkManager
        every { mockActivity.lifecycle } returns lifecycleRegistry
        every { mockServerRepository.current } returns currentUser
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    @After
    fun tearDown() = WholphinDispatchers.reset()

    private fun createService() =
        LatestNextUpSchedulerService(
            context = mockActivity,
            serverRepository = mockServerRepository,
            workManagerProvider = workManagerProvider,
        ).also {
            it.dispatcher = testDispatcher
        }

    @Test
    fun ignores_initial_null_and_cancels_latestNextUp_work_when_session_ends() =
        runTest(testDispatcher) {
            createService()
            advanceUntilIdle()
            verify(exactly = 0) { workManagerProvider.get() }

            currentUser.value = profile()
            advanceUntilIdle()
            currentUser.value = null
            advanceUntilIdle()

            verify(exactly = 1) { mockWorkManager.cancelUniqueWork(LatestNextUpWorker.WORK_NAME) }
            verify(exactly = 0) { mockWorkManager.cancelUniqueWork(SuggestionsWorker.WORK_NAME) }
        }

    @Test
    fun `restore enqueues immediately but only the first cleanup is delayed`() =
        runTest(testDispatcher) {
            createService()
            runCurrent()
            val owner = profile()
            currentUser.value = owner
            runCurrent()

            val request = slot<PeriodicWorkRequest>()
            verify(exactly = 1) {
                mockWorkManager.enqueueUniquePeriodicWork(
                    LatestNextUpWorker.WORK_NAME,
                    ExistingPeriodicWorkPolicy.REPLACE,
                    capture(request),
                )
            }
            val spec = request.captured.workSpec
            assertEquals(owner.server.id.toString(), spec.input.getString(LatestNextUpWorker.PARAM_SERVER_ID))
            assertEquals(owner.user.id.toString(), spec.input.getString(LatestNextUpWorker.PARAM_USER_ID))
            assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
            assertEquals(BackoffPolicy.EXPONENTIAL, spec.backoffPolicy)
            assertEquals(15.minutes.inWholeMilliseconds, spec.backoffDelayDuration)
            spec.lastEnqueueTime = 0L
            assertEquals(if (BuildConfig.KID_PROFILES_ENABLED) 15_000L else 0L, spec.calculateNextRunTime())
            spec.periodCount = 1
            assertEquals(4.hours.inWholeMilliseconds, spec.calculateNextRunTime())

            // A profile edit must not restart the initial delay or an in-progress backoff.
            currentUser.value = owner.copy(user = owner.user.copy(name = "Renamed"))
            advanceUntilIdle()
            verify(exactly = 1) { mockWorkManager.enqueueUniquePeriodicWork(any(), any(), any()) }
            currentUser.value = null
            advanceUntilIdle()
            verify(exactly = 1) { mockWorkManager.cancelUniqueWork(LatestNextUpWorker.WORK_NAME) }
        }

    @Test
    fun `a direct profile switch replaces pending cleanup on the same server`() =
        runTest(testDispatcher) {
            val first = profile()
            val next = profile(serverId = first.server.id)
            currentUser.value = first
            createService()
            runCurrent()
            currentUser.value = next
            runCurrent()

            val requests = mutableListOf<PeriodicWorkRequest>()
            verify(exactly = 2) {
                mockWorkManager.enqueueUniquePeriodicWork(
                    LatestNextUpWorker.WORK_NAME,
                    ExistingPeriodicWorkPolicy.REPLACE,
                    capture(requests),
                )
            }
            assertEquals(
                listOf(first.user.id.toString(), next.user.id.toString()),
                requests.map { it.workSpec.input.getString(LatestNextUpWorker.PARAM_USER_ID) },
            )
        }

    @Test
    fun `switching servers during preparation never submits the old request`() =
        runTest(testDispatcher) {
            val first = profile()
            val next = profile(userId = first.user.id)
            currentUser.value = first
            every { workManagerProvider.get() } answers {
                currentUser.value = next
                mockWorkManager
            }
            createService()
            advanceUntilIdle()

            val request = slot<PeriodicWorkRequest>()
            verify(exactly = 1) {
                mockWorkManager.enqueueUniquePeriodicWork(LatestNextUpWorker.WORK_NAME, any(), capture(request))
            }
            assertEquals(
                next.server.id.toString(),
                request.captured.workSpec.input
                    .getString(LatestNextUpWorker.PARAM_SERVER_ID),
            )
        }

    @Test
    fun `signing out during preparation only cancels`() =
        runTest(testDispatcher) {
            currentUser.value = profile()
            every { workManagerProvider.get() } answers {
                currentUser.value = null
                mockWorkManager
            }
            createService()
            advanceUntilIdle()

            verify(exactly = 1) { mockWorkManager.cancelUniqueWork(LatestNextUpWorker.WORK_NAME) }
            verify(exactly = 0) { mockWorkManager.enqueueUniquePeriodicWork(any(), any(), any()) }
        }
}
