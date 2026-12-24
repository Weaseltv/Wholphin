package com.github.damontecres.wholphin.services.tvprovider

import android.app.Application
import android.content.pm.PackageManager
import androidx.appcompat.app.AppCompatActivity
import androidx.work.Operation
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.CurrentUser
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.kids.KidProtectionStore
import com.github.damontecres.wholphin.test.currentUser
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import com.google.common.util.concurrent.Futures
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [30])
class TvProviderSchedulerServiceTest {
    private val dispatcher = StandardTestDispatcher()
    private val session = MutableStateFlow<CurrentUser?>(null)
    private val epoch = MutableStateFlow(0L)

    /** The user whose launcher rows are scheduled now, or null when nothing is */
    private var scheduled: String? = null
    private val done = mockk<Operation> { every { result } returns Futures.immediateFuture(Operation.SUCCESS) }
    private val workManager =
        mockk<WorkManager> {
            every { cancelUniqueWork(TvProviderWorker.WORK_NAME) } answers {
                scheduled = null
                done
            }
            every { enqueueUniquePeriodicWork(TvProviderWorker.WORK_NAME, any(), any()) } answers {
                scheduled = thirdArg<PeriodicWorkRequest>().workSpec.input.getString(TvProviderWorker.PARAM_USER_ID)
                done
            }
        }

    @Before
    fun setUp() = WholphinDispatchers.configure(dispatcher)

    @After
    fun tearDown() = WholphinDispatchers.reset()

    private fun signIn(user: CurrentUser?) {
        session.value = user
        epoch.value += 1
    }

    @Test
    fun `the last session's schedule wins when an earlier one is slow`() =
        runTest(dispatcher) {
            assumeTrue(BuildConfig.KID_PROFILES_ENABLED)
            val activity = Robolectric.buildActivity(AppCompatActivity::class.java).create().get()
            shadowOf(activity.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, true)
            val first = currentUser()
            val next = currentUser(serverId = first.server.id)
            var wait = 0L
            TvProviderSchedulerService(
                context = activity,
                serverRepository =
                    mockk<ServerRepository> {
                        every { current } returns session
                        every { sessionEpoch } returns epoch
                    },
                workManagerProvider = { workManager },
                kidProtectionStore =
                    mockk<KidProtectionStore> {
                        every { isProtected } returns MutableStateFlow(false)
                        coEvery { isProtected() } coAnswers {
                            delay(wait)
                            false
                        }
                    },
            )
            advanceUntilIdle()

            wait = 1_000
            signIn(first)
            runCurrent()
            wait = 0
            signIn(next)
            advanceUntilIdle()
            assertEquals(next.user.id.toString(), scheduled)

            wait = 1_000
            signIn(first)
            runCurrent()
            wait = 0
            signIn(null)
            advanceUntilIdle()
            assertEquals(null, scheduled)
        }
}
