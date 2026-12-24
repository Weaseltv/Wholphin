package com.github.damontecres.wholphin.services.tvprovider

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.workDataOf
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.CurrentUser
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.kids.KidProtectionStore
import com.github.damontecres.wholphin.kids.ProfileKind
import com.github.damontecres.wholphin.kids.profileKind
import com.github.damontecres.wholphin.ui.collectLatestIn
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.util.ExceptionHandler
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.qualifiers.ActivityContext
import dagger.hilt.android.scopes.ActivityScoped
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * Schedules the [TvProviderWorker] to update the OS resume watching row
 */
@ActivityScoped
class TvProviderSchedulerService
    @Inject
    constructor(
        @param:ActivityContext private val context: Context,
        private val serverRepository: ServerRepository,
        private val workManagerProvider: dagger.Lazy<WorkManager>,
        private val kidProtectionStore: KidProtectionStore,
    ) {
        private val activity = (context as AppCompatActivity)

        private val supportsTvProvider =
            // TODO <=25 has limited support
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

        private val changeMutex = Mutex()

        /**
         * Changes the scheduled work off the main thread. Called inside `collectLatest`, which ends the previous
         * change before it starts the next, so an earlier session's cancel or schedule never lands after a later one's.
         */
        private suspend fun change(block: suspend () -> Unit) =
            withContext(WholphinDispatchers.IO) {
                try {
                    changeMutex.withLock { block() }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.e(ex, "Couldn't update the launcher rows schedule")
                }
            }

        init {
            // Kid content rules (review round 2): driven by the session epoch, which goes up on every change, so a quick
            // kid -> adult -> same kid can't be conflated away (the session value would look unchanged)
            var hadSession = false
            serverRepository.sessionEpoch.collectLatestIn(activity.lifecycleScope) {
                val user = serverRepository.current.value
                val shouldCancel = hadSession || user != null
                if (user != null) hadSession = true
                if (!shouldCancel && !(supportsTvProvider && BuildConfig.KID_PROFILES_ENABLED)) {
                    return@collectLatestIn
                }
                change {
                    if (shouldCancel) {
                        workManagerProvider.get().cancelUniqueWork(TvProviderWorker.WORK_NAME)
                    }
                    if (!supportsTvProvider) return@change
                    if (BuildConfig.KID_PROFILES_ENABLED) {
                        // Kid content rules (contract section 10, review round 3): a protected TV shows no
                        // launcher rows for any profile, since the TV's home screen is outside the profile gate.
                        // Unprotected, any change still stops runs started for the previous session
                        if (kidProtectionStore.isProtected()) {
                            if (!shouldCancel) {
                                workManagerProvider.get().cancelUniqueWork(TvProviderWorker.WORK_NAME)
                            }
                            LauncherRows.clear(context)
                            return@change
                        }
                        if (shouldCancel) LauncherRows.invalidate()
                    }
                    // Schedule a new worker whenever the user changes
                    if (user != null) schedulePeriodic(user)
                }
            }
        }

        private suspend fun schedulePeriodic(user: CurrentUser) {
            Timber.i("Scheduling TvProviderWorker for ${user.user}")
            workManagerProvider
                .get()
                .enqueueUniquePeriodicWork(
                    uniqueWorkName = TvProviderWorker.WORK_NAME,
                    existingPeriodicWorkPolicy = ExistingPeriodicWorkPolicy.UPDATE,
                    request =
                        PeriodicWorkRequestBuilder<TvProviderWorker>(
                            repeatInterval = 1.hours.toJavaDuration(),
                        ).setBackoffCriteria(
                            BackoffPolicy.LINEAR,
                            15.minutes.toJavaDuration(),
                        ).setInputData(
                            workDataOf(
                                TvProviderWorker.PARAM_USER_ID to user.user.id.toString(),
                                TvProviderWorker.PARAM_SERVER_ID to user.server.id.toString(),
                            ),
                        ).setInitialDelay(60.seconds.toJavaDuration())
                            .build(),
                ).await()
        }

        init {
            if (BuildConfig.KID_PROFILES_ENABLED && supportsTvProvider) {
                // Review round 3: protection turning on (or the app starting protected) takes the launcher rows down.
                // Review round 4: turning it off brings back the unprotected behaviour, scheduled updates for the
                // current profile, with the rows refreshed now
                var wasProtected: Boolean? = null
                kidProtectionStore.isProtected.collectLatestIn(activity.lifecycleScope) { protected ->
                    val before = wasProtected
                    wasProtected = protected
                    if (protected) {
                        change {
                            workManagerProvider.get().cancelUniqueWork(TvProviderWorker.WORK_NAME)
                            LauncherRows.clear(context)
                        }
                    } else if (before == true) {
                        change {
                            LauncherRows.invalidate()
                            serverRepository.current.value?.let { schedulePeriodic(it) }
                            // After the invalidation, so the refresh isn't taken for a run from before it
                            launchOneTimeRefresh()
                        }
                    }
                }
            }
        }

        /**
         * Run the [TvProviderWorker] as a one-off instead of scheduled
         */
        fun launchOneTimeRefresh() {
            if (supportsTvProvider) {
                activity.lifecycleScope.launchIO(ExceptionHandler()) {
                    serverRepository.current.value?.let { user ->
                        Timber.i("Scheduling on-time TvProviderWorker for ${user.user}")
                        workManagerProvider.get().enqueue(
                            OneTimeWorkRequestBuilder<TvProviderWorker>()
                                .setInputData(
                                    workDataOf(
                                        TvProviderWorker.PARAM_USER_ID to user.user.id.toString(),
                                        TvProviderWorker.PARAM_SERVER_ID to user.server.id.toString(),
                                    ),
                                ).build(),
                        )
                    }
                }
            }
        }
    }
