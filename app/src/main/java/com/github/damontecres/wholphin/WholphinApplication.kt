package com.github.damontecres.wholphin

import android.app.Application
import android.os.Build
import android.os.Process
import android.os.StrictMode
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import coil3.SingletonImageLoader
import com.github.damontecres.wholphin.data.AppDatabase
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.kids.KidProtectionStore
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.services.hilt.AuthOkHttpClient
import com.github.damontecres.wholphin.services.hilt.IoCoroutineScope
import com.github.damontecres.wholphin.services.hilt.StandardOkHttpClient
import com.github.damontecres.wholphin.services.preload.PreloadManager
import com.github.damontecres.wholphin.ui.CoilConfig
import com.github.damontecres.wholphin.util.CrashReportSenderFactory
import com.github.damontecres.wholphin.util.EarlyCrashHandler
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttp
import okhttp3.OkHttpClient
import okhttp3.Request
import org.acra.ACRA
import org.acra.ReportField
import org.acra.collector.CustomDataCollector
import org.acra.collector.LogCatCollector
import org.acra.collector.PackageManagerCollector
import org.acra.collector.SharedPreferencesCollector
import org.acra.collector.SimpleValuesCollector
import org.acra.collector.StacktraceCollector
import org.acra.collector.TimeCollector
import org.acra.config.LimitingReportAdministrator
import org.acra.config.dialog
import org.acra.data.StringFormat
import org.acra.interaction.DialogInteraction
import org.acra.ktx.initAcra
import org.acra.plugins.SimplePluginLoader
import org.acra.startup.LimiterStartupProcessor
import org.acra.startup.UnapprovedStartupProcessor
import org.jellyfin.sdk.Jellyfin
import org.jellyfin.sdk.model.ServerVersion
import timber.log.Timber
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
        val robolectric = Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
        val shouldWarm = !ACRA.isACRASenderServiceProcess() && !robolectric
        allowBackgroundWarmup = shouldWarm
        if (shouldWarm && !PerfFeatures.benchmark) {
            // Overlap DNS resolution with Hilt injection and MainActivity.onCreate with zero OkHttp/Hilt contention.
            startEarlyDnsWarmup()
        }
        // ACRA itself starts once Home is up. A crash before that starts it on the spot, at no cost to a normal start.
        if (shouldWarm && BuildConfig.BUILD_TYPE != "benchmark") {
            Thread.setDefaultUncaughtExceptionHandler(
                EarlyCrashHandler(Thread.getDefaultUncaughtExceptionHandler(), ::startCrashReporter),
            )
        }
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
        if (shouldWarm) {
            // 1. Warm TCP + TLS/HTTP2 socket to the media server on the shared ConnectionPool FIRST,
            // riding on the DNS lookup started before super.onCreate().
            // Unauthenticated /System/Ping is safe for every profile (never touches Seerr/Requests).
            if (!PerfFeatures.benchmark) {
                applicationIO.launch { preconnectMediaServer() }
            }
            // 2. Warm local stores (DataStore, Room, KidProtectionStore) before MainActivity.onCreate.
            prepareLocalStores()
            // 3. Register Coil's singleton factory lazily without constructing ImageLoader or opening
            // DiskLruCache yet; MainActivity triggers warmCoilDiskCacheAsync() after alpha_first_draw
            // so Coil initialization never competes with MainActivity.onCreate() or the TLS handshake.
            CoilConfig.installEarly(
                context = this,
                okHttpClientProvider = { authOkHttpClient.get() },
            )
        }
        // Defer playback preload cleanup so it does not contend with cold startup. PreloadManager.prepare()
        // still calls initialize() synchronously if playback begins earlier. Skip under Robolectric and the
        // ACRA sender process so a delayed background coroutine cannot outlive a unit test.
        if (shouldWarm) {
            applicationIO.launch {
                delay(PRELOAD_INIT_DELAY_MS)
                preloadManager.get().initialize()
            }
        }
        PerfTrace.preloadScheduled()
        if (BuildConfig.BUILD_TYPE == "benchmark") return
        if (!robolectric) {
            // Initialize ACRA off the main thread after cold-start first frame, TLS handshake,
            // and initial Home paint so it never competes with startup CPU/IO.
            applicationIO.launch {
                delay(ACRA_INIT_DELAY_MS)
                startCrashReporter()
            }
        }
        PerfTrace.applicationReady()
    }

    private val crashReporterLock = Any()
    private var crashReporterStarted = false

    /** Starts ACRA once: after start-up, or from [EarlyCrashHandler] if the app crashes before that. */
    private fun startCrashReporter() {
        synchronized(crashReporterLock) {
            if (crashReporterStarted) return
            crashReporterStarted = true
            // Product name for the user-visible crash dialog, read from app_name so EVERY
            // flavor is correct automatically: upstream flavors keep their own name, the
            // rebranded flavor gets its own. This was hardcoded to "Wholphin", which meant a
            // rebranded build told the user a product name they had never heard of at the
            // worst possible moment. Captured out here because the initAcra lambda has its
            // own receiver and getString would not resolve against the Application inside it.
            val productName = getString(R.string.app_name)
            initAcra {
                buildConfigClass = BuildConfig::class.java
                reportFormat = StringFormat.JSON
                excludeMatchingSharedPreferencesKeys = listOf()
                pluginLoader =
                    SimplePluginLoader(
                        SimpleValuesCollector::class.java,
                        PackageManagerCollector::class.java,
                        CustomDataCollector::class.java,
                        LogCatCollector::class.java,
                        SharedPreferencesCollector::class.java,
                        StacktraceCollector::class.java,
                        TimeCollector::class.java,
                        DialogInteraction::class.java,
                        LimitingReportAdministrator::class.java,
                        LimiterStartupProcessor::class.java,
                        UnapprovedStartupProcessor::class.java,
                        CrashReportSenderFactory::class.java,
                    )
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
        }
    }

    private fun startEarlyDnsWarmup() {
        Thread(
            {
                runCatching {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
                    val baseUrl =
                        ServerRepository
                            .getServerSharedPreferences(this)
                            .getString(ServerRepository.SERVER_URL_KEY, null)
                            ?.takeIf { it.isNotBlank() }
                            ?: BuildConfig.DEFAULT_SERVER_URL
                    val host =
                        baseUrl
                            .trim()
                            .takeIf { it.isNotBlank() }
                            ?.let { URI(it).host }
                            ?.takeIf { it.isNotBlank() }
                            ?: return@runCatching
                    InetAddress.getAllByName(host)
                }
            },
            "wp-dns-warmup",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun preconnectMediaServer() {
        val baseUrl =
            runCatching {
                ServerRepository
                    .getServerSharedPreferences(this)
                    .getString(ServerRepository.SERVER_URL_KEY, null)
                    ?.takeIf { it.isNotBlank() }
            }.getOrNull() ?: BuildConfig.DEFAULT_SERVER_URL
        if (baseUrl.isBlank()) return
        val normalized = baseUrl.trimEnd('/')
        val pingUrl = "$normalized/System/Ping".toHttpUrlOrNull() ?: return
        val ready = CompletableDeferred<Unit>()
        preconnectState = PreconnectState(normalized, ready)
        try {
            // Shares StandardOkHttpClient's ConnectionPool so scopedApi GET /Users/Me multiplexes onto
            // the same HTTP/2 socket as soon as TLS completes (connectionAcquired), avoiding a second
            // competing TLS handshake.
            val listener =
                object : EventListener() {
                    override fun connectionAcquired(
                        call: Call,
                        connection: Connection,
                    ) {
                        ready.complete(Unit)
                    }

                    override fun callFailed(
                        call: Call,
                        ioe: IOException,
                    ) {
                        ready.complete(Unit)
                    }
                }
            val client =
                standardOkHttpClient
                    .get()
                    .newBuilder()
                    .eventListener(listener)
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(5, TimeUnit.SECONDS)
                    .callTimeout(6, TimeUnit.SECONDS)
                    .build()
            val request =
                Request
                    .Builder()
                    .url(pingUrl)
                    .get()
                    .build()
            client.newCall(request).execute().use { /* connection now pooled */ }
        } catch (_: Exception) {
            // Best-effort warmup only; real requests handle offline/error states.
        } finally {
            ready.complete(Unit)
        }
    }

    @Inject
    lateinit var preloadManager: dagger.Lazy<PreloadManager>

    @Inject
    @IoCoroutineScope
    lateinit var applicationIO: CoroutineScope

    @Inject
    lateinit var workerFactory: dagger.Lazy<HiltWorkerFactory>

    @Inject
    @StandardOkHttpClient
    lateinit var standardOkHttpClient: dagger.Lazy<OkHttpClient>

    @Inject
    @AuthOkHttpClient
    lateinit var authOkHttpClient: dagger.Lazy<OkHttpClient>

    @Inject
    lateinit var startupPreferences: dagger.Lazy<DataStore<AppPreferences>>

    @Inject
    lateinit var startupDatabase: dagger.Lazy<AppDatabase>

    @Inject
    lateinit var startupProtection: dagger.Lazy<KidProtectionStore>

    @Volatile
    private var allowBackgroundWarmup = false

    private val localReadStarted = AtomicBoolean(false)
    private val coilWarmupStarted = AtomicBoolean(false)

    /**
     * Warm Coil's DiskLruCache journal on IO after MainActivity delivers its first frame so Coil
     * initialization never competes with MainActivity.onCreate() or the TLS handshake.
     */
    internal fun warmCoilDiskCacheAsync() {
        // Before CoilConfig is installed this would create Coil's default loader for the whole app
        if (!allowBackgroundWarmup || !CoilConfig.isInstalled || !coilWarmupStarted.compareAndSet(false, true)) return
        applicationIO.launch {
            runCatching {
                SingletonImageLoader
                    .get(this@WholphinApplication)
                    .diskCache
                    ?.openSnapshot("__wp_warmup__")
                    ?.close()
            }
        }
    }

    /**
     * Open the local stores on IO while views and dependencies are being created.
     * No account is selected or read here. Idempotent across Application.onCreate and MainActivity.onCreate.
     */
    internal fun prepareLocalStores() {
        if (!PerfFeatures.home || !localReadStarted.compareAndSet(false, true)) return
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
                .setWorkerFactory(workerFactory.get())
                .build()

    private class PreconnectState(
        val baseUrl: String,
        val ready: CompletableDeferred<Unit>,
    )

    companion object {
        private const val ACRA_INIT_DELAY_MS = 1_500L
        private const val PRELOAD_INIT_DELAY_MS = 2_000L
        private const val PRECONNECT_AWAIT_MAX_MS = 200L

        @Volatile
        private var preconnectState: PreconnectState? = null

        /**
         * If cold-start HTTP/2 preconnect to [serverUrl] is currently finishing its TLS handshake,
         * briefly join its `connectionAcquired` signal so `GET /Users/Me` multiplexes onto that
         * warm HTTP/2 socket instead of launching a second competing TLS handshake.
         */
        suspend fun awaitMediaPreconnect(serverUrl: String) {
            val state = preconnectState ?: return
            if (state.ready.isCompleted) return
            if (state.baseUrl != serverUrl.trimEnd('/')) return
            withTimeoutOrNull(PRECONNECT_AWAIT_MAX_MS) { state.ready.await() }
        }

        lateinit var instance: WholphinApplication
            private set

        val minimumServerVersion: ServerVersion get() = Jellyfin.minimumVersion
    }
}
