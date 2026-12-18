package com.github.damontecres.wholphin.services

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import androidx.hilt.work.HiltWorker
import androidx.lifecycle.lifecycleScope
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.CurrentUser
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.isSameIdentity
import com.github.damontecres.wholphin.util.ExceptionHandler
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ActivityContext
import dagger.hilt.android.scopes.ActivityScoped
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@HiltWorker
class LatestNextUpWorker
    @AssistedInject
    constructor(
        @Assisted private val context: Context,
        @Assisted workerParams: WorkerParameters,
        private val serverRepository: ServerRepository,
        private val api: ApiClient,
        private val latestNextUpService: LatestNextUpService,
    ) : CoroutineWorker(context, workerParams) {
        override suspend fun doWork(): Result {
            Timber.d("Start")
            val serverId =
                inputData.getString(PARAM_SERVER_ID)?.toUUIDOrNull() ?: return Result.failure()
            val userId =
                inputData.getString(PARAM_USER_ID)?.toUUIDOrNull() ?: return Result.failure()

            if (BuildConfig.KID_PROFILES_ENABLED) {
                val epoch = serverRepository.sessionEpoch.value
                WorkerSession.check(serverRepository, serverId, userId)?.let { return it }

                fun current() = serverRepository.sessionEpoch.value == epoch && WorkerSession.isCurrent(serverRepository, serverId, userId)
                return try {
                    latestNextUpService.updateRemovedFromNextUp(userId, ::current)
                    WorkerSession.check(serverRepository, serverId, userId) ?: if (current()) Result.success() else Result.retry()
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.e(ex, "Error during updateRemovedFromNextUp")
                    Result.retry()
                }
            }
            try {
                if (api.baseUrl.isNullOrBlank() || api.accessToken.isNullOrBlank()) {
                    // Not active
                    var currentUser = serverRepository.current.value
                    if (currentUser == null) {
                        serverRepository.restoreSession(serverId, userId)
                        currentUser = serverRepository.current.value
                    }
                    if (currentUser == null) {
                        Timber.w("No user found during run")
                        return Result.failure()
                    }
                }
                latestNextUpService.updateRemovedFromNextUp(userId)
                return Result.success()
            } catch (ex: Exception) {
                Timber.e(ex, "Error during updateRemovedFromNextUp")
                return Result.retry()
            }
        }

        companion object {
            const val WORK_NAME = "com.github.damontecres.wholphin.services.LatestNextUpWorker"
            const val PARAM_USER_ID = "userId"
            const val PARAM_SERVER_ID = "serverId"
        }
    }

@ActivityScoped
class LatestNextUpSchedulerService
    @Inject
    constructor(
        @param:ActivityContext private val context: Context,
        private val serverRepository: ServerRepository,
        private val workManagerProvider: dagger.Lazy<WorkManager>,
    ) {
        private val activity =
            (context as? AppCompatActivity)
                ?: throw IllegalStateException(
                    "SuggestionsSchedulerService requires an AppCompatActivity context, but received: ${context::class.java.name}",
                )

        // Exposed for testing
        internal var dispatcher: CoroutineDispatcher = WholphinDispatchers.IO

        init {
            activity.lifecycleScope.launch(WholphinDispatchers.Main + ExceptionHandler()) {
                var hadSession = false
                serverRepository.current
                    .distinctUntilChanged { before, after -> before.isSameIdentity(after) }
                    .collect { user ->
                        if (user == null) {
                            if (!hadSession) return@collect
                        } else {
                            hadSession = true
                        }
                        try {
                            syncWork(user)
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            Timber.e(ex, "Could not schedule Next Up cleanup")
                        }
                    }
            }
        }

        private suspend fun syncWork(user: CurrentUser?) {
            val (manager, request) =
                withContext(dispatcher) {
                    workManagerProvider.get() to user?.let { buildRequest(it.user.id, it.server.id) }
                }

            // Session changes commit on Main. Recheck after preparation and submit without suspending.
            if (!user.isSameIdentity(serverRepository.current.value)) return
            if (request == null) {
                manager.cancelUniqueWork(LatestNextUpWorker.WORK_NAME)
            } else {
                manager.enqueueUniquePeriodicWork(
                    uniqueWorkName = LatestNextUpWorker.WORK_NAME,
                    existingPeriodicWorkPolicy = ExistingPeriodicWorkPolicy.REPLACE,
                    request = request,
                )
            }
        }

        private fun buildRequest(
            userId: UUID,
            serverId: UUID,
        ): PeriodicWorkRequest {
            val constraints =
                Constraints
                    .Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            val periodicWorkRequestBuilder =
                PeriodicWorkRequestBuilder<LatestNextUpWorker>(
                    repeatInterval = 4.hours.toJavaDuration(),
                ).setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    15.minutes.toJavaDuration(),
                ).setConstraints(constraints)
                    .setInputData(
                        workDataOf(
                            LatestNextUpWorker.PARAM_USER_ID to userId.toString(),
                            LatestNextUpWorker.PARAM_SERVER_ID to serverId.toString(),
                        ),
                    )
            // Home applies dismissals. Only the scan that expires them needs to wait.
            if (BuildConfig.KID_PROFILES_ENABLED) {
                periodicWorkRequestBuilder.setInitialDelay(15.seconds.toJavaDuration())
            }
            return periodicWorkRequestBuilder.build()
        }
    }
