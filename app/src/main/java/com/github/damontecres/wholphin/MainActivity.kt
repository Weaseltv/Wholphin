package com.github.damontecres.wholphin

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.KeyEvent
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.doOnPreDraw
import androidx.datastore.core.DataStore
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.kids.KidSessionGateImpl
import com.github.damontecres.wholphin.kids.ProfileChooserLock
import com.github.damontecres.wholphin.leanback.home.HomeFragment
import com.github.damontecres.wholphin.leanback.setup.UserListFragment
import com.github.damontecres.wholphin.leanback.shell.AppShell
import com.github.damontecres.wholphin.leanback.shell.DestinationFragment
import com.github.damontecres.wholphin.leanback.shell.InjectedLongPress
import com.github.damontecres.wholphin.leanback.shell.NavHost
import com.github.damontecres.wholphin.leanback.shell.NavHostState
import com.github.damontecres.wholphin.leanback.shell.OrphanPageFragment
import com.github.damontecres.wholphin.leanback.shell.ScreenHost
import com.github.damontecres.wholphin.leanback.widget.card.CardFrameView
import com.github.damontecres.wholphin.leanback.widget.card.HeldKeys
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.PlayerBackend
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.AppUpgradeHandler
import com.github.damontecres.wholphin.services.BackdropService
import com.github.damontecres.wholphin.services.DatePlayedInvalidationService
import com.github.damontecres.wholphin.services.DeviceProfileService
import com.github.damontecres.wholphin.services.HomeSettingsService
import com.github.damontecres.wholphin.services.IntentResult
import com.github.damontecres.wholphin.services.IntentService
import com.github.damontecres.wholphin.services.KeepScreenOnService
import com.github.damontecres.wholphin.services.LatestNextUpSchedulerService
import com.github.damontecres.wholphin.services.LibraryDisplayInfoCache
import com.github.damontecres.wholphin.services.NavDrawerService
import com.github.damontecres.wholphin.services.NavTiming
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.services.PlaybackLifecycleObserver
import com.github.damontecres.wholphin.services.RefreshRateService
import com.github.damontecres.wholphin.services.SavedHome
import com.github.damontecres.wholphin.services.ServerEventListener
import com.github.damontecres.wholphin.services.SetupDestination
import com.github.damontecres.wholphin.services.SetupNavigationManager
import com.github.damontecres.wholphin.services.SuggestionsSchedulerService
import com.github.damontecres.wholphin.services.UpdateChecker
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.services.UserSwitchListener
import com.github.damontecres.wholphin.services.WhatsNewService
import com.github.damontecres.wholphin.services.hilt.AuthOkHttpClient
import com.github.damontecres.wholphin.services.tvprovider.TvProviderSchedulerService
import com.github.damontecres.wholphin.ui.CoilConfig
import com.github.damontecres.wholphin.ui.coachmark.CoachMarkTour
import com.github.damontecres.wholphin.ui.collectLatestIn
import com.github.damontecres.wholphin.ui.components.isKidOrUnknown
import com.github.damontecres.wholphin.ui.launchDefault
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.playback.PlayExternalViewModel
import com.github.damontecres.wholphin.ui.showToast
import com.github.damontecres.wholphin.util.ExceptionHandler
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.requestSerializersModule
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlin.time.Duration.Companion.hours

/**
 * The app's single activity. No-Compose UI (2026-11-22): its content is the View frame of `leanback.shell.AppShell`
 * (setup layer, side menu, pages, backdrop, overlays); it implements [ScreenHost] for the pages.
 */
@AndroidEntryPoint
class MainActivity :
    AppCompatActivity(),
    ScreenHost {
    private val viewModel: MainActivityViewModel by viewModels()
    private val playExternalViewModel: PlayExternalViewModel by viewModels()

    @Inject
    lateinit var userPreferencesDataStore: DataStore<AppPreferences>

    @Inject
    lateinit var userPreferencesService: UserPreferencesService

    @AuthOkHttpClient
    @Inject
    lateinit var okHttpClient: dagger.Lazy<OkHttpClient>

    @Inject
    lateinit var navigationManager: NavigationManager

    @Inject
    lateinit var setupNavigationManager: SetupNavigationManager

    @Inject
    lateinit var updateChecker: UpdateChecker

    @Inject
    lateinit var coachMarkTour: CoachMarkTour

    @Inject
    lateinit var whatsNewService: WhatsNewService

    @Inject
    lateinit var playbackLifecycleObserver: dagger.Lazy<PlaybackLifecycleObserver>

    @Inject
    lateinit var refreshRateService: dagger.Lazy<RefreshRateService>

    @Inject
    lateinit var userSwitchListener: UserSwitchListener

    @Inject
    lateinit var tvProviderSchedulerService: dagger.Lazy<TvProviderSchedulerService>

    @Inject
    lateinit var libraryDisplayInfoCache: dagger.Lazy<LibraryDisplayInfoCache>

    @Inject
    lateinit var suggestionsSchedulerService: dagger.Lazy<SuggestionsSchedulerService>

    @Inject
    lateinit var latestNextUpSchedulerService: dagger.Lazy<LatestNextUpSchedulerService>

    @Inject
    lateinit var backdropService: BackdropService

    @Inject
    lateinit var navDrawerService: NavDrawerService

    @Inject
    lateinit var homeSettingsService: HomeSettingsService

    // Deferred until after first draw so cold startup is not slowed by WebSocket/playback/WorkManager setup.
    @Inject
    lateinit var serverEventListener: dagger.Lazy<ServerEventListener>

    @Inject
    lateinit var datePlayedInvalidationService: dagger.Lazy<DatePlayedInvalidationService>

    @Inject
    lateinit var keepScreenOnService: dagger.Lazy<KeepScreenOnService>

    @Inject
    lateinit var deviceProfileService: dagger.Lazy<DeviceProfileService>

    @Inject lateinit var requestStatusRepository: com.github.damontecres.wholphin.services.RequestStatusRepository
    private var requestStatusJob: Job? = null
    private var updateCheckJob: Job? = null
    private var deferredServicesJob: Job? = null
    private var deferredServicesWired = false

    @Inject
    lateinit var intentService: dagger.Lazy<IntentService>

    @Inject
    lateinit var profileChooserLock: ProfileChooserLock

    private var signInAutomatically = true
    private var playerBackend: PlayerBackend? = null

    // Cold launches have no stack to decode. Build the SDK serializers only for state save/restore.
    private val json by lazy(LazyThreadSafetyMode.NONE) {
        Json {
            classDiscriminator = "_type"
            serializersModule = requestSerializersModule
        }
    }

    private val fragmentFactory = ShellFragmentFactory()
    private lateinit var shell: AppShell

    /** The signed-in user's preferences for the pages (null until first read) */
    private val preferencesState = MutableStateFlow(lastPreferences)
    override val userPreferences: StateFlow<UserPreferences?> = preferencesState.asStateFlow()

    private var stopFrameMetrics: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        if (BuildConfig.BUILD_TYPE == "alpha" && intent.getBooleanExtra("weaselplex.measure", false)) {
            intent.removeExtra("weaselplex.measure")
            PerfTrace.startAlpha()
        }
        (application as? WholphinApplication)?.prepareLocalStores()
        // Pages a recreated activity restores keep their destinations through NavHostState; after the process was
        // killed those are gone, so stand-ins are restored instead and the shell builds the pages again
        val savedKeys = savedInstanceState?.getStringArrayList(KEY_PAGE_KEYS)
        fragmentFactory.dropPages = savedInstanceState != null && (savedKeys == null || savedKeys.any { !NavHostState.has(it) })
        supportFragmentManager.fragmentFactory = fragmentFactory
        super.onCreate(savedInstanceState)
        PerfTrace.stage("activity_injected")
        stopFrameMetrics = PerfTrace.watch(window)
        fragmentFactory.dropPages = false
        instance = this
        Timber.i("MainActivity.onCreate: savedInstanceState is null=${savedInstanceState == null}")

        val backStackStr = savedInstanceState?.getString(KEY_BACK_STACK)
        val restoredBackStack =
            if (backStackStr != null) {
                try {
                    json.decodeFromString<List<Destination>>(backStackStr)
                } catch (ex: Exception) {
                    // Best-effort: a previously persisted back stack we can no longer decode
                    // must not crash startup; fall back to a fresh start destination.
                    Timber.w(ex, "Could not restore back stack; starting fresh")
                    null
                }
            } else {
                null
            }
        if (restoredBackStack != null) {
            Timber.d("Restoring back stack")
            var backStack = restoredBackStack
            if (!playExternalViewModel.launched.value) {
                val lastDest = backStack.lastOrNull()
                if (lastDest.isPlayback) {
                    Timber.v("Restoring back stack without playback")
                    backStack = backStack.toMutableList().apply { removeAt(lastIndex) }
                }
            }
            navigationManager.backStack = backStack.toMutableList()
        } else {
            navigationManager.backStack = mutableListOf(Destination.Home())
        }

        viewModel.serverRepository.currentUserFlow
            .onEach { user ->
                withContext(WholphinDispatchers.Main) {
                    // The user-guide capture build (Alpha only) never blocks screen capture.
                    if (user?.hasPin == true && !BuildConfig.GUIDE_CAPTURE) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    }
                }
            }.catch { ex ->
                Timber.e(ex, "Error with settings flag secure")
            }.launchIn(lifecycleScope)

        userPreferencesDataStore.data.collectLatestIn(lifecycleScope) { prefs ->
            signInAutomatically = prefs.signInAutomatically
            playerBackend = prefs.playbackPreferences.playerBackend
        }

        lifecycleScope.launch {
            userPreferencesService.flow.collect {
                lastPreferences = it
                preferencesState.value = it
            }
        }

        PerfTrace.stage("activity_start_restore")
        val startup = viewModel.appStart(intent)

        AppShell.dropRestoredSetup(this)
        shell =
            AppShell(
                this,
                AppShell.Deps(
                    navigationManager = navigationManager,
                    setupNavigationManager = setupNavigationManager,
                    backdropService = backdropService,
                    updateChecker = updateChecker,
                    requestStatusRepository = requestStatusRepository,
                    coachMarkTour = coachMarkTour,
                    whatsNewService = whatsNewService,
                    navDrawerService = navDrawerService,
                    homeSettingsService = homeSettingsService,
                    serverRepository = viewModel.serverRepository,
                    userPreferences = userPreferences,
                    hideContentOnStop = ::hideContentOnStop,
                    installImageLoader = { prefs ->
                        CoilConfig.install(
                            context = this@MainActivity,
                            prefs = prefs.appPreferences,
                            okHttpClientProvider = { okHttpClient.get() },
                            debugLogging = false,
                            enableCache = true,
                        )
                    },
                ),
            )
        setContentView(shell.root)
        onBackPressedDispatcher.addCallback(this, shell.backCallback)
        shell.start()
        PerfTrace.stage("shell_started")
        navigationManager.backStackFlow
            .onEach { stack ->
                if (!deferredServicesWired && stack.lastOrNull().isPlayback) {
                    wireDeferredServices()
                }
            }.launchIn(lifecycleScope)
        window.decorView.doOnPreDraw {
            // Defer Coil disk-cache warmup and account-free Home view prebuilding until AFTER
            // Android finishes painting Frame 1 (TotalTime) so nothing contends with initial draw or TLS.
            window.decorView.postOnAnimation {
                (application as? WholphinApplication)?.warmCoilDiskCacheAsync()
                window.decorView.postDelayed(
                    {
                        if (!isDestroyed && !isFinishing && viewModel.serverRepository.current.value == null) {
                            HomeFragment.prebuildEmptyRows(this@MainActivity)
                            window.decorView.post {
                                if (!isDestroyed && !isFinishing && viewModel.serverRepository.current.value == null) {
                                    HomeFragment.preseedEmptyRowsCards(this@MainActivity, 3)
                                }
                                window.decorView.post {
                                    if (!isDestroyed && !isFinishing && viewModel.serverRepository.current.value == null) {
                                        HomeFragment.preseedEmptyRowsCards(this@MainActivity, 3)
                                    }
                                }
                            }
                        }
                    },
                    16L,
                )
            }
            deferredServicesJob?.cancel()
            deferredServicesJob =
                lifecycleScope.launch(WholphinDispatchers.Main) {
                    delay(DEFERRED_SERVICES_DELAY_MS)
                    wireDeferredServices()
                }
        }
        traceAlphaEntry(startup)
    }

    private fun wireDeferredServices() {
        deferredServicesJob?.cancel()
        deferredServicesJob = null
        if (deferredServicesWired || isDestroyed) return
        deferredServicesWired = true
        lifecycle.addObserver(playbackLifecycleObserver.get())
        // Home observes the result and applies the normal profile and popup rules.
        lifecycleScope.launchIO { whatsNewService.check() }
        keepScreenOnService
            .get()
            .keepScreenOn
            .onEach { keepScreenOn ->
                Timber.v("keepScreenOn: %s", keepScreenOn)
                withContext(WholphinDispatchers.Main) {
                    if (keepScreenOn) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }
            }.catch { ex ->
                Timber.e(ex, "Error with keepScreenOn")
            }.launchIn(lifecycleScope)
        tvProviderSchedulerService.get()
        suggestionsSchedulerService.get()
        latestNextUpSchedulerService.get()
        serverEventListener.get()
        datePlayedInvalidationService.get()
        // The first look at the TV's codecs takes a while: do it before the first Play, once Home has settled
        lifecycleScope.launchDefault {
            setupNavigationManager.backStackFlow.first { it.lastOrNull() is SetupDestination.AppContent }
            delay(CODEC_CHECK_DELAY_MS)
            deviceProfileService.get().mediaCodecCapabilitiesTest.supportsAVC()
        }
    }

    /** Retained pages have already fired their per-view markers. Observe this entry independently. */
    private fun traceAlphaEntry(startup: Job) {
        if (BuildConfig.BUILD_TYPE != "alpha") return
        val trace = PerfTrace.token() ?: return
        val root = window.decorView
        root.postOnAnimation { PerfTrace.stage("alpha_frame_callback", trace) }
        root.doOnPreDraw { PerfTrace.stage("alpha_first_draw", trace) }
        lifecycleScope.launch {
            startup.join()
            if (startup.isCancelled || PerfTrace.token() != trace) return@launch
            val setup = setupNavigationManager.backStack.lastOrNull()
            val chooser = setup is SetupDestination.UserList
            val home = setup is SetupDestination.AppContent && navigationManager.backStack.lastOrNull() is Destination.Home
            PerfTrace.stage(
                when {
                    chooser -> "alpha_target_chooser"
                    home -> "alpha_target_home"
                    else -> "alpha_target_other"
                },
                trace,
            )
            if (!chooser && !home) return@launch
            root.viewTreeObserver.addOnPreDrawListener(
                object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        if (PerfTrace.token() == trace && setupNavigationManager.backStack.lastOrNull() === setup) {
                            val focused = currentFocus ?: return true
                            if (!hasWindowFocus() || !focused.isShown || !focused.isEnabled || !focused.isClickable ||
                                !focused.isLaidOut || (home && focused !is CardFrameView)
                            ) {
                                return true
                            }
                            val attached =
                                supportFragmentManager.fragments.any {
                                    (if (home) it is HomeFragment else it is UserListFragment) &&
                                        it.isVisible && it.view?.findFocus() === focused
                                }
                            if (!attached) return true
                            PerfTrace.stage(if (home) "alpha_home_card_focused" else "alpha_chooser_focused", trace)
                        }
                        root.viewTreeObserver.removeOnPreDrawListener(this)
                        return true
                    }
                },
            )
            root.postInvalidateOnAnimation()
        }
    }

    /**
     * Kid profiles (plan 4.5): on a TV with more than one profile, hide the last profile's screen when the app
     * stops so it never flashes on return, unless the stop is for the external player or one of the app's own
     * activities
     */
    private fun hideContentOnStop(): Boolean =
        profileChooserLock.enabled &&
            profileChooserLock.multiProfile.value &&
            !playExternalViewModel.launched.value &&
            !profileChooserLock.transientLaunchPending

    override fun clearBackdrop() = shell.clearBackdrop()

    override fun focusNavDrawer(): Boolean = shell.focusNavDrawer()

    override fun startActivityForResult(
        intent: Intent,
        requestCode: Int,
        options: Bundle?,
    ) {
        // Trailers, voice search, the installer, the external player...: returning from these is exempt
        // from the "always return to the profile screen" rule
        profileChooserLock.onTransientLaunch()
        super.startActivityForResult(intent, requestCode, options)
    }

    private val injectedLongPress = InjectedLongPress()

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) NavTiming.remoteAction()
        // Lists scroll steadily while an arrow key is held
        HeldKeys.onKeyEvent(event)
        // The coach-mark tour takes the remote while it runs, so nothing moves underneath it
        if (coachMarkTour.onKey(event)) return true
        // OK long-pressed by a phone remote app or adb arrives as one flagged event: open the long-click action
        if (injectedLongPress.onKey(event, currentFocus?.findFocus())) return true
        // Then the top page's own key handling (the old page-level onPreviewKeyEvent), then normal dispatch
        if (::shell.isInitialized && shell.dispatchPreviewKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (::shell.isInitialized) shell.onWindowFocusChanged()
    }

    override fun onResume() {
        super.onResume()
        if (BuildConfig.BUILD_TYPE == "alpha") PerfTrace.stage("alpha_resumed")
        Timber.d("onResume")
        profileChooserLock.onActivityResumed()
        viewModel.appResume()
        if (::shell.isInitialized) shell.onWindowFocusChanged()
    }

    override fun onRestart() {
        super.onRestart()
        Timber.d("onRestart")
        val exempt = playExternalViewModel.launched.value or profileChooserLock.consumeExemptReturn()
        viewModel.appStart(null, fromBackground = true, exemptReturn = exempt)
        if (!playExternalViewModel.launched.value) {
            // If restarting during playback that is not external, go back a page
            val lastDest = navigationManager.backStack.lastOrNull()
            if (lastDest.isPlayback) {
                Timber.v("onRestart: go back from playback")
                navigationManager.goBack()
            }
        }
    }

    override fun onStop() {
        if (BuildConfig.BUILD_TYPE == "alpha") {
            stopFrameMetrics?.invoke()
            stopFrameMetrics = null
            PerfTrace.stopAlpha()
        }
        super.onStop()
        Timber.d("onStop")
        profileChooserLock.onActivityStopped(externalPlayer = playExternalViewModel.launched.value)
        libraryDisplayInfoCache.get().flushInBackground()
        if (deferredServicesWired) {
            tvProviderSchedulerService.get().launchOneTimeRefresh()
        }
    }

    override fun onPause() {
        super.onPause()
        Timber.d("onPause")
        if (::shell.isInitialized) shell.onWindowFocusChanged()
    }

    override fun onStart() {
        super.onStart()
        if (BuildConfig.BUILD_TYPE == "alpha") PerfTrace.stage("alpha_started")
        Timber.d("onStart")
        profileChooserLock.onActivityStarted()
        startPeriodicUpdateCheck()
        requestStatusJob?.cancel()
        requestStatusJob =
            lifecycleScope.launchIO {
                repeatOnLifecycle(Lifecycle.State.STARTED) { requestStatusRepository.runForeground() }
            }
    }

    /**
     * WeaselFin: check for an update when the app comes to the foreground and then every
     * [UPDATE_CHECK_INTERVAL] while it stays there. TV users rarely fully close the app, so a
     * check only at start could miss a release for days. The loop stops while the activity is
     * stopped and restarts on the next start; the popup's own 12-hour rule still decides
     * whether the same release is offered again.
     */
    private fun startPeriodicUpdateCheck() {
        updateCheckJob?.cancel()
        updateCheckJob =
            lifecycleScope.launchDefault {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    delay(INITIAL_UPDATE_CHECK_DELAY_MS)
                    // Back from "Install unknown apps" (perhaps restarted by Android): carry on
                    if (UpdateChecker.ACTIVE) updateChecker.checkPendingInstall()
                    while (isActive) {
                        val appPreferences = userPreferencesDataStore.data.first()
                        if (UpdateChecker.ACTIVE && appPreferences.autoCheckForUpdates) {
                            try {
                                updateChecker.maybePromptForUpdate(appPreferences.updateUrl)
                            } catch (ex: Exception) {
                                Timber.w(ex, "Exception during update check")
                            }
                        }
                        delay(UPDATE_CHECK_INTERVAL)
                    }
                }
            }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::shell.isInitialized) shell.discardLibrary()
        super.onSaveInstanceState(outState)
        Timber.d("onSaveInstanceState")
        try {
            val str = json.encodeToString(navigationManager.backStack.toList())
            outState.putString(KEY_BACK_STACK, str)
        } catch (ex: Exception) {
            // Best-effort: some destinations carry types we can't serialize; skip persisting
            // the back stack rather than crashing in onSaveInstanceState.
            Timber.w(ex, "Could not persist back stack; skipping")
        }
        outState.putStringArrayList(
            KEY_PAGE_KEYS,
            ArrayList(supportFragmentManager.fragments.mapNotNull { it.tag?.takeIf { tag -> tag.startsWith(NavHost.TAG_PREFIX) } }),
        )
        outState.putBoolean(KEY_EXTERNAL_PLAYER, playerBackend == PlayerBackend.EXTERNAL_PLAYER)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        Timber.d("onRestoreInstanceState")
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::shell.isInitialized) shell.discardLibrary()
    }

    override fun onDestroy() {
        deferredServicesJob?.cancel()
        deferredServicesJob = null
        HomeFragment.clearPrebuiltEmptyRows(this)
        if (::shell.isInitialized) shell.discardLibrary()
        stopFrameMetrics?.invoke()
        stopFrameMetrics = null
        super.onDestroy()
        Timber.d("onDestroy")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        Timber.d("onConfigurationChanged: newConfig=%s", newConfig)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        Timber.v("onNewIntent")
        val measure = BuildConfig.BUILD_TYPE == "alpha" && intent.getBooleanExtra("weaselplex.measure", false)
        if (measure) {
            intent.removeExtra("weaselplex.measure")
            PerfTrace.startAlpha(returning = true)
            if (stopFrameMetrics == null) stopFrameMetrics = PerfTrace.watch(window)
        }
        setIntent(intent)
        if (!deferredServicesWired && !intentService.get().isNormalLaunch(intent)) {
            wireDeferredServices()
        }
        val startup = viewModel.appStart(intent)
        if (measure) traceAlphaEntry(startup)
    }

    fun changeDisplayMode(modeId: Int) {
        lifecycleScope.launch(WholphinDispatchers.Main + ExceptionHandler(autoToast = true)) {
            try {
                val attrs = window.attributes
                if (attrs.preferredDisplayModeId != modeId) {
                    Timber.d("Switch preferredDisplayModeId to %s", modeId)
                    window.attributes = attrs.apply { preferredDisplayModeId = modeId }
                }
            } catch (ex: Exception) {
                Timber.e(ex, "Error switching preferredDisplayModeId to %s", modeId)
                Toast
                    .makeText(this@MainActivity, "Error changing display mode", Toast.LENGTH_SHORT)
                    .show()
            }
        }
    }

    /** Restores a stand-in for pages whose destinations were lost with the process (see [onCreate]) */
    private class ShellFragmentFactory : FragmentFactory() {
        var dropPages = false

        override fun instantiate(
            classLoader: ClassLoader,
            className: String,
        ): Fragment {
            if (dropPages && DestinationFragment::class.java.isAssignableFrom(loadFragmentClass(classLoader, className))) {
                return OrphanPageFragment()
            }
            return super.instantiate(classLoader, className)
        }
    }

    companion object {
        private const val KEY_BACK_STACK = "backStack"
        private const val KEY_PAGE_KEYS = "lbShellPages"
        private val UPDATE_CHECK_INTERVAL = 1.hours
        private const val INITIAL_UPDATE_CHECK_DELAY_MS = 2_000L
        private const val DEFERRED_SERVICES_DELAY_MS = 2_200L
        private const val CODEC_CHECK_DELAY_MS = 3_000L
        private const val KEY_EXTERNAL_PLAYER = "extPlayer"

        /** The last preferences read in this process, so pages a recreated activity restores can read them at once */
        @Volatile
        private var lastPreferences: UserPreferences? = null

        lateinit var instance: MainActivity
            private set
    }
}

@HiltViewModel
class MainActivityViewModel
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val preferences: DataStore<AppPreferences>,
        val serverRepository: ServerRepository,
        private val setupNavigationManager: SetupNavigationManager,
        private val navigationManager: NavigationManager,
        private val savedHome: SavedHome,
        private val backdropService: BackdropService,
        private val appUpgradeHandler: AppUpgradeHandler,
        private val intentService: IntentService,
        private val kidSessionGate: KidSessionGateImpl,
        private val profileChooserLock: ProfileChooserLock,
    ) : ViewModel() {
        private val mutex = Mutex()
        private val upgradeChecked = AtomicBoolean(false)

        private fun launchUpgradeCheck() {
            if (PerfFeatures.benchmark) return
            if (!upgradeChecked.compareAndSet(false, true)) return
            viewModelScope.launchIO {
                try {
                    delay(UPGRADE_CHECK_DELAY_MS)
                    val needUpgrade = appUpgradeHandler.needUpgrade()
                    if (needUpgrade) {
                        showToast(
                            context,
                            context.getString(
                                R.string.updated_toast,
                                appUpgradeHandler.currentVersion.toString(),
                            ),
                        )
                        appUpgradeHandler.run()
                    }
                    appUpgradeHandler.copySubfont(false)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.w(ex, "Error during background app upgrade check")
                }
            }
        }

        /**
         * @param fromBackground the activity is restarting (Home, another app, sleep, the system screensaver)
         * @param exemptReturn returning from the external player or one of the app's own activities
         */
        fun appStart(
            intent: Intent?,
            fromBackground: Boolean = false,
            exemptReturn: Boolean = false,
        ): Job {
            return viewModelScope.launchDefault {
                mutex.withLock {
                    if (BuildConfig.KID_PROFILES_ENABLED) {
                        try {
                            kidAppStart(intent, fromBackground, exemptReturn)
                        } catch (ex: Exception) {
                            Timber.e(ex, "Error during appStart")
                            setupNavigationManager.navigateTo(SetupDestination.ServerList)
                        }
                        return@withLock
                    }
                    try {
                        val result = intent?.let { intentService.parseIntent(intent) }
                        when (result) {
                            is IntentResult.Error -> {
                                val current = serverRepository.current.value
                                val destination =
                                    if (current != null) {
                                        SetupDestination.UserList(current.server)
                                    } else {
                                        SetupDestination.ServerList
                                    }
                                setupNavigationManager.navigateTo(destination)
                                Timber.e("Error parsing intent: %s", result.message)
                                showToast(context, result.message)
                                return@withLock
                            }

                            is IntentResult.Target -> {
                                val current = serverRepository.current.value
                                if (current != null) {
                                    Timber.i("Received valid intent, switching to AppContent")

                                    if (result.addHomeToBackStack) {
                                        navigationManager.reloadHome()
                                    } else {
                                        navigationManager.backStack.clear()
                                    }
                                    navigationManager.backStack.addAll(result.destinations)

                                    setupNavigationManager.navigateTo(
                                        SetupDestination.AppContent(current),
                                    )
                                } else {
                                    // This should never happen, but just reset app state if it does
                                    setupNavigationManager.navigateTo(SetupDestination.ServerList)
                                    Timber.e("Error parsing intent, no user is active")
                                    showToast(context, "An error occurred parsing the intent")
                                }
                                return@withLock
                            }

                            IntentResult.Unavailable -> {
                                showUnavailable()
                                return@withLock
                            }

                            IntentResult.NoOp,
                            null,
                            -> {
                                // No-op, proceed below
                            }
                        }
                    } catch (ex: Exception) {
                        Timber.e(ex, "Error parsing intent")
                    }

                    try {
                        launchUpgradeCheck()
                        val prefs =
                            preferences.data.firstOrNull() ?: AppPreferences.getDefaultInstance()
                        val profileProtected =
                            serverRepository.current.value
                                ?.user
                                ?.isProtected == true
                        if (prefs.signInAutomatically && !profileProtected) {
                            val current =
                                serverRepository.restoreSession(
                                    prefs.currentServerId?.toUUIDOrNull(),
                                    prefs.currentUserId?.toUUIDOrNull(),
                                )
                            if (current != null) {
                                if (current.user.isProtected) {
                                    setupNavigationManager.navigateTo(
                                        SetupDestination.UserList(
                                            current.server,
                                        ),
                                    )
                                } else {
                                    // Restored
                                    setupNavigationManager.navigateTo(
                                        SetupDestination.AppContent(
                                            current,
                                        ),
                                    )
                                }
                            } else {
                                // Did not restore
                                setupNavigationManager.navigateTo(SetupDestination.ServerList)
                            }
                        } else {
                            setupNavigationManager.navigateTo(SetupDestination.Loading)
                            backdropService.clearBackdrop()
                            val currentServerId = prefs.currentServerId?.toUUIDOrNull()
                            if (currentServerId != null) {
                                val currentServer =
                                    serverRepository.serverDao.getServer(currentServerId)?.server
                                if (currentServer != null) {
                                    setupNavigationManager.navigateTo(
                                        SetupDestination.UserList(
                                            currentServer,
                                        ),
                                    )
                                } else {
                                    setupNavigationManager.navigateTo(SetupDestination.ServerList)
                                }
                            } else {
                                setupNavigationManager.navigateTo(SetupDestination.ServerList)
                            }
                        }
                    } catch (ex: Exception) {
                        Timber.e(ex, "Error during appStart")
                        setupNavigationManager.navigateTo(SetupDestination.ServerList)
                    }
                }
            }
        }

        /**
         * Kid profiles start/return (plan 4.1, 4.2, 4.5). Reads the saved row and the switch gate before any
         * restore; with more than one profile saved for the server every return lands on the profile screen.
         */
        private suspend fun kidAppStart(
            intent: Intent?,
            fromBackground: Boolean,
            exemptReturn: Boolean,
        ) {
            val prefs = preferences.data.firstOrNull() ?: AppPreferences.getDefaultInstance()
            val startupTrace = PerfTrace.token()
            PerfTrace.stage("session_preferences", startupTrace)
            val current = serverRepository.current.value
            // A deep link's own server first; after the chooser cleared the saved ids and the process died, the
            // pinned (or only) server, so the profile count, and with it the chooser-first rule, still applies
            // Same target resolution as IntentService's restore: only a complete server + user pair counts
            val target = intent?.let { intentService.intentTarget(it) }
            val serverId =
                target?.serverId
                    ?: current?.server?.id
                    ?: prefs.currentServerId?.toUUIDOrNull()
                    ?: profileChooserLock.lastProfile?.server?.id
                    ?: profileChooserLock.fallbackServerId()
            val multiProfile = profileChooserLock.appliesTo(serverId)
            PerfTrace.stage("session_chooser_checked", startupTrace)

            if (intent != null && !intentService.isNormalLaunch(intent)) {
                if (multiProfile) {
                    // Launcher tile / deep link: open the chooser holding the target (plan 4.5)
                    val owner =
                        target?.userId
                            ?: current?.user?.id
                            ?: prefs.currentUserId?.toUUIDOrNull()
                            ?: profileChooserLock.lastProfile?.user?.id
                    profileChooserLock.hold(intent, owner)
                    showChooser(serverId)
                } else {
                    handleIntentResult(intentService.parseIntent(intent))
                }
                return
            }
            if (fromBackground && exemptReturn && current != null) {
                // Back from the external player or a transient activity: carry on where we were
                return
            }

            // Run PackageManager/SharedPreferences upgrade & MPV subfont check off the auth critical path.
            launchUpgradeCheck()

            if (multiProfile) {
                showChooser(serverId)
                return
            }
            val profileProtected = current?.user?.isProtected == true
            if (prefs.signInAutomatically && !profileProtected) {
                val lastServerId = prefs.currentServerId?.toUUIDOrNull() ?: current?.server?.id
                val lastUserId = prefs.currentUserId?.toUUIDOrNull() ?: current?.user?.id
                val trace = PerfTrace.token()
                if (lastServerId != null && lastUserId != null) {
                    PerfTrace.stage("auto_restore_start", trace)
                    if (current == null && PerfFeatures.home) {
                        // Only class initialization can overlap the gate. No account, file or content is involved.
                        viewModelScope.launchDefault {
                            PerfTrace.stage("home_serializers_start", trace)
                            savedHome.prepareSerializers()
                            HomeSettingsService.prepareSerializers()
                            PerfTrace.stage("home_serializers_ready", trace)
                        }
                    }
                }
                // Strictly private speculative decode for an unprotected single-profile adult TV while
                // GET /Users/Me is in flight. Never exposed to any StateFlow/ViewModel/Coil/log until
                // live verification confirms the same adult profile, and cancelled/discarded otherwise.
                val speculativeCancelled = AtomicBoolean(false)
                val speculativeLocalPrepared = AtomicBoolean(false)
                val speculative: Deferred<SavedHome.Saved?>? =
                    if (current == null && PerfFeatures.home && !PerfFeatures.benchmark && lastServerId != null && lastUserId != null) {
                        viewModelScope.async(WholphinDispatchers.IO) {
                            try {
                                val candidate =
                                    serverRepository.serverDao
                                        .getServer(lastServerId)
                                        ?.users
                                        ?.takeIf { it.size == 1 }
                                        ?.singleOrNull { it.id == lastUserId }
                                        ?.takeIf { it.policyState == PolicyState.ADULT && it.maxParentalRating == null && !it.isProtected }
                                        ?: return@async null
                                if (serverRepository.isDeviceProtected() || speculativeCancelled.get()) return@async null
                                speculativeLocalPrepared.set(true)
                                HomeSettingsService.prepareSpeculativeLocal(
                                    scope = viewModelScope,
                                    context = context,
                                    serverId = candidate.serverId,
                                    userId = candidate.id,
                                    profileRowId = candidate.rowId,
                                )
                                if (speculativeCancelled.get()) {
                                    HomeSettingsService.clearSpeculativeLocal()
                                    return@async null
                                }
                                savedHome.decodeSpeculative(candidate)
                            } catch (ex: CancellationException) {
                                throw ex
                            } catch (_: Exception) {
                                null
                            }
                        }
                    } else {
                        null
                    }
                var handedOff = false
                var keepSpeculativeLocal = false
                try {
                    val restored = kidSessionGate.restoreGated(lastServerId, lastUserId)
                    if (restored != null) {
                        PerfTrace.stage("auto_restore_verified", trace)
                        if (current == null) {
                            @OptIn(ExperimentalCoroutinesApi::class)
                            val readySpeculative =
                                speculative?.takeUnless { it.isCompleted && runCatching { it.getCompleted() }.getOrNull() == null }
                            val verifiedAdult =
                                (readySpeculative != null || speculativeLocalPrepared.get()) &&
                                    !isKidOrUnknown(restored.user) &&
                                    SavedHome.permitsSnapshot(serverRepository.currentUserDto?.policy)
                            if (verifiedAdult) keepSpeculativeLocal = true
                            if (readySpeculative != null && verifiedAdult) {
                                handedOff = true
                                savedHome.prepare(viewModelScope, serverRepository, restored.user, readySpeculative)
                            } else {
                                speculative?.cancel()
                                savedHome.prepare(viewModelScope, serverRepository, restored.user)
                            }
                        }
                        setupNavigationManager.navigateTo(SetupDestination.AppContent(restored))
                    } else if (lastServerId != null && lastUserId != null) {
                        // Protected, gated or missing: the chooser decides (PIN, parent unlock)
                        showChooser(lastServerId)
                    } else {
                        setupNavigationManager.navigateTo(SetupDestination.ServerList)
                    }
                } finally {
                    if (!handedOff) speculative?.cancel()
                    if (!keepSpeculativeLocal) {
                        speculativeCancelled.set(true)
                        HomeSettingsService.clearSpeculativeLocal()
                    }
                }
            } else {
                showChooser(serverId)
            }
        }

        private suspend fun showChooser(serverId: java.util.UUID?) {
            setupNavigationManager.navigateTo(SetupDestination.Loading)
            backdropService.clearBackdrop()
            val server = serverId?.let { serverRepository.serverDao.getServer(it)?.server }
            if (server != null) {
                setupNavigationManager.navigateTo(SetupDestination.UserList(server))
            } else {
                setupNavigationManager.navigateTo(SetupDestination.ServerList)
            }
        }

        private suspend fun handleIntentResult(result: IntentResult) {
            when (result) {
                is IntentResult.Error -> {
                    val current = serverRepository.current.value
                    setupNavigationManager.navigateTo(
                        if (current != null) SetupDestination.UserList(current.server) else SetupDestination.ServerList,
                    )
                    Timber.e("Error parsing intent: %s", result.message)
                    showToast(context, result.message)
                }

                is IntentResult.Target -> {
                    val current = serverRepository.current.value
                    if (current != null) {
                        if (result.addHomeToBackStack) {
                            navigationManager.reloadHome()
                        } else {
                            navigationManager.backStack.clear()
                        }
                        navigationManager.backStack.addAll(result.destinations)
                        setupNavigationManager.navigateTo(SetupDestination.AppContent(current))
                    } else {
                        setupNavigationManager.navigateTo(SetupDestination.ServerList)
                        showToast(context, "An error occurred parsing the intent")
                    }
                }

                IntentResult.Unavailable -> {
                    showUnavailable()
                }

                IntentResult.NoOp -> {}
            }
        }

        /** Kid content rules (contract section 10): a deep link to a hidden title opens home instead */
        private suspend fun showUnavailable() {
            showToast(context, context.getString(R.string.kid_content_item_unavailable))
            val current = serverRepository.current.value
            if (current != null) {
                navigationManager.reloadHome()
                setupNavigationManager.navigateTo(SetupDestination.AppContent(current))
            } else {
                setupNavigationManager.navigateTo(SetupDestination.ServerList)
            }
        }

        /**
         * The profile's rating limit changed while it stayed signed in. The open pages were cleared with the limit they
         * were read under and don't load again by themselves, so the app content is built anew, as when the app restarts.
         */
        private fun showUnderNewLimit() {
            val shown = (setupNavigationManager.backStack.lastOrNull() as? SetupDestination.AppContent)?.current ?: return
            val current = serverRepository.current.value ?: return
            if (shown.user.rowId != current.user.rowId || shown == current) return
            Timber.i("Building the pages again under the profile's new limit")
            // Building the player's page again would start the title over
            if (navigationManager.backStack.lastOrNull().isPlayback) navigationManager.goBack()
            setupNavigationManager.navigateTo(SetupDestination.AppContent(current))
        }

        fun appResume() {
            // A cold restore validates its own profile. Only refresh a session that was already active on resume.
            val epoch = serverRepository.sessionEpoch.value
            if (serverRepository.current.value == null) return
            viewModelScope.launchDefault {
                mutex.withLock {
                    if (serverRepository.sessionEpoch.value != epoch || serverRepository.current.value == null) return@withLock
                    try {
                        Timber.v("Updating userDto")
                        serverRepository.updateUserDto()
                        if (serverRepository.sessionEpoch.value != epoch) showUnderNewLimit()
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.w(ex, "Error during appResume")
                    }
                }
            }
        }

        companion object {
            private const val UPGRADE_CHECK_DELAY_MS = 2_500L
        }
    }

internal val Destination?.isPlayback: Boolean
    get() =
        this is Destination.Playback ||
            this is Destination.PlaybackList ||
            this is Destination.Slideshow
