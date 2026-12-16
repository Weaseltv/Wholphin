package com.github.damontecres.wholphin

import android.app.Application
import android.os.Build
import android.os.StrictMode
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.github.damontecres.wholphin.data.AppDatabase
import com.github.damontecres.wholphin.kids.KidProtectionStore
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.services.hilt.IoCoroutineScope
import com.github.damontecres.wholphin.services.preload.PreloadManager
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.OkHttp
import org.acra.ACRA
import org.acra.ReportField
import org.acra.config.dialog
import org.acra.data.StringFormat
import org.acra.ktx.initAcra
import org.jellyfin.sdk.Jellyfin
import org.jellyfin.sdk.model.ServerVersion
import timber.log.Timber
import javax.inject.Inject

@HiltAndroidApp
class WholphinApplication :
    Application(),
    Configuration.Provider {
    init {
        instance = this

        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        } else {
            Timber.plant(
                object : Timber.Tree() {
                    override fun isLoggable(
                        tag: String?,
                        priority: Int,
                    ): Boolean = priority >= Log.INFO

                    override fun log(
                        priority: Int,
                        tag: String?,
                        message: String,
                        t: Throwable?,
                    ) {
                        Log.println(priority, tag ?: "Wholphin", message)
                    }
                },
            )
        }
    }

    override fun onCreate() {
        PerfTrace.processLaunch()
        super.onCreate()
        PerfTrace.applicationInjected()
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy
                    .Builder()
                    .detectNetwork()
                    .penaltyLog()
                    .penaltyDeathOnNetwork()
                    .build(),
            )
//            StrictMode.setVmPolicy(
//                StrictMode.VmPolicy
//                    .Builder()
//                    .detectAll()
//                    .penaltyLog()
//                    .build(),
//            )
        }
        OkHttp.initialize(this)
        // Do not construct the playback client while Android binds the application. prepare()
        // also initializes the singleton and waits for cleanup before using the store.
        applicationIO.launch { preloadManager.get().initialize() }
        PerfTrace.preloadScheduled()
        // Product name for the user-visible crash dialog, read from app_name so EVERY
        // flavor is correct automatically: upstream flavors keep their own name, the
        // rebranded flavor gets its own. This was hardcoded to "Wholphin", which meant a
        // rebranded build told the user a product name they had never heard of at the
        // worst possible moment. Captured out here because the initAcra lambda has its
        // own receiver and getString would not resolve against the Application inside it.
        if (BuildConfig.BUILD_TYPE == "benchmark") return
        val productName = getString(R.string.app_name)
        initAcra {
            buildConfigClass = BuildConfig::class.java
            reportFormat = StringFormat.JSON
            excludeMatchingSharedPreferencesKeys = listOf()
            reportContent =
                listOf(
                    ReportField.ANDROID_VERSION,
                    ReportField.APP_VERSION_CODE,
                    ReportField.APP_VERSION_NAME,
                    ReportField.BRAND,
                    // ReportField.BUILD_CONFIG,
                    // ReportField.BUILD,
                    ReportField.CUSTOM_DATA,
                    ReportField.LOGCAT,
                    ReportField.PHONE_MODEL,
                    ReportField.PRODUCT,
                    ReportField.REPORT_ID,
                    ReportField.SHARED_PREFERENCES,
                    ReportField.STACK_TRACE,
                    ReportField.USER_COMMENT,
                    ReportField.USER_CRASH_DATE,
                )
            dialog {
                text =
                    "$productName has crashed! Would you like to attempt to " +
                    "send a crash report to your Jellyfin server?"
                title = "$productName Crash Report"
                positiveButtonText = "Send"
                negativeButtonText = "Do not send"
            }
            reportSendFailureToast = "Crash report failed to send"
            reportSendSuccessToast = "Sent crash report!"
        }
        ACRA.errorReporter.putCustomData("SDK_INT", Build.VERSION.SDK_INT.toString())
        PerfTrace.applicationReady()
    }

    @Inject
    lateinit var preloadManager: dagger.Lazy<PreloadManager>

    @Inject
    @IoCoroutineScope
    lateinit var applicationIO: CoroutineScope

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var startupPreferences: dagger.Lazy<DataStore<AppPreferences>>

    @Inject
    lateinit var startupDatabase: dagger.Lazy<AppDatabase>

    @Inject
    lateinit var startupProtection: dagger.Lazy<KidProtectionStore>

    private var localReadStarted = false

    /**
     * Called on the main thread by the first activity, before its injection. Open the local
     * stores while its views and dependencies are being created.
     * No account is selected or read here. A worker-only process doesn't start this work.
     */
    internal fun prepareLocalStores() {
        if (!PerfFeatures.home || localReadStarted) return
        localReadStarted = true
        val trace = PerfTrace.token()

        fun prepare(
            stage: String,
            read: suspend () -> Unit,
        ) {
            applicationIO.launch {
                try {
                    read()
                    PerfTrace.stage(stage, trace)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (_: Exception) {
                    // The normal first read still owns error handling and all policy checks.
                    PerfTrace.stage("local_prepare_failed", trace)
                }
            }
        }
        prepare("local_preferences_ready") { startupPreferences.get().data.first() }
        prepare("local_database_ready") { startupDatabase.get().openHelper.readableDatabase }
        if (BuildConfig.KID_PROFILES_ENABLED) {
            // Warm the separate preferences file. The gate always reads it again.
            prepare("local_protection_ready") { startupProtection.get().isProtected() }
        }
    }

    override val workManagerConfiguration: Configuration
        get() =
            Configuration
                .Builder()
                .setWorkerFactory(workerFactory)
                .build()

    companion object {
        lateinit var instance: WholphinApplication
            private set

        val minimumServerVersion: ServerVersion get() = Jellyfin.minimumVersion
    }
}
