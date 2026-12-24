package com.github.damontecres.wholphin.ui.main

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.size.Scale
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.ApprovedHomeLayout
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.HomeRowConfig
import com.github.damontecres.wholphin.kids.isStaleSession
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.HomePagePreferences
import com.github.damontecres.wholphin.preferences.PrefContentScale
import com.github.damontecres.wholphin.services.BackdropService
import com.github.damontecres.wholphin.services.DatePlayedService
import com.github.damontecres.wholphin.services.FavoriteWatchManager
import com.github.damontecres.wholphin.services.HomeFreshness
import com.github.damontecres.wholphin.services.HomePageResolvedSettings
import com.github.damontecres.wholphin.services.HomeRowConfigDisplay
import com.github.damontecres.wholphin.services.HomeSettingsService
import com.github.damontecres.wholphin.services.HomeTiming
import com.github.damontecres.wholphin.services.ImageUrlService
import com.github.damontecres.wholphin.services.KidHomeContent
import com.github.damontecres.wholphin.services.LatestNextUpService
import com.github.damontecres.wholphin.services.LibraryDisplayInfoCache
import com.github.damontecres.wholphin.services.MediaManagementService
import com.github.damontecres.wholphin.services.NavDrawerService
import com.github.damontecres.wholphin.services.NavTiming
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.NetworkAvailability
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.services.RecentlyAddedShows
import com.github.damontecres.wholphin.services.RememberedTabService
import com.github.damontecres.wholphin.services.SavedCollections
import com.github.damontecres.wholphin.services.SavedHome
import com.github.damontecres.wholphin.services.SavedLibraryRows
import com.github.damontecres.wholphin.services.SearchIndexService
import com.github.damontecres.wholphin.services.SearchProfile
import com.github.damontecres.wholphin.services.ServerReportService
import com.github.damontecres.wholphin.services.StreamingCollections
import com.github.damontecres.wholphin.services.StreamingOrderService
import com.github.damontecres.wholphin.services.StreamingQuickListService
import com.github.damontecres.wholphin.services.deleteItem
import com.github.damontecres.wholphin.services.isNetworkFailure
import com.github.damontecres.wholphin.ui.components.isKidOrUnknown
import com.github.damontecres.wholphin.ui.data.RowColumn
import com.github.damontecres.wholphin.ui.detail.WatchlistViewModel
import com.github.damontecres.wholphin.ui.launchDefault
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.main.settings.Library
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.showToast
import com.github.damontecres.wholphin.ui.util.EmptyStringProvider
import com.github.damontecres.wholphin.util.ExceptionHandler
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.RequestPager
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.api.UserPolicy
import timber.log.Timber
import java.net.SocketException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Provider
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds

@HiltViewModel
class HomeViewModel
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        val navigationManager: NavigationManager,
        val serverRepository: ServerRepository,
        val serverReportService: ServerReportService,
        private val navDrawerService: NavDrawerService,
        private val homeSettingsService: HomeSettingsService,
        private val favoriteWatchManager: FavoriteWatchManager,
        private val datePlayedService: DatePlayedService,
        private val backdropService: BackdropService,
        private val preferences: DataStore<AppPreferences>,
        private val mediaManagementService: MediaManagementService,
        private val latestNextUpService: LatestNextUpService,
        private val streamingOrderService: StreamingOrderService,
        private val quickListService: StreamingQuickListService,
        private val networkAvailability: NetworkAvailability,
        private val savedHome: SavedHome,
        private val recentlyAddedShows: RecentlyAddedShows,
        private val searchIndex: Provider<SearchIndexService>,
        private val imageUrlService: ImageUrlService,
        private val libraryDisplayInfoCache: LibraryDisplayInfoCache,
        private val rememberedTabService: RememberedTabService,
        private val savedLibraryRows: Provider<SavedLibraryRows>,
        private val savedCollections: Provider<SavedCollections>,
    ) : ViewModel() {
        private val _state = MutableStateFlow(HomeState.EMPTY)

        /** Home as loaded; the page shows [shown] */
        val state: StateFlow<HomeState> = _state

        private fun needsShowsExtras(state: HomeState): Boolean =
            state.homeRows.any { row ->
                row is HomeRowLoadingState.Success &&
                    RecentlyAddedShows.isShowsRow(row.rowType) &&
                    row.items !is RequestPager<*> &&
                    row.items.any(RecentlyAddedShows::isShowCard)
            }

        /**
         * What the page shows: [state] with each Recently Added TV Shows card carrying its badge count and show overview
         * as loaded so far ([RecentlyAddedShows], owner 2026-12-08), from the moment the row is on screen.
         * Fast-paths opening/empty states when [RecentlyAddedShows.loaded] is empty and no show cards need extras,
         * avoiding an unnecessary [WholphinDispatchers.Default] thread hop on saved Home paint.
         */
        val shown: StateFlow<HomeState> =
            combine(_state, recentlyAddedShows.loaded) { state, loaded ->
                when {
                    loaded.counts.isEmpty() && loaded.overviews.isEmpty() && !needsShowsExtras(state) -> {
                        state
                    }

                    loaded.counts.isEmpty() && loaded.overviews.isEmpty() -> {
                        // Marking empty RecentlyAddedExtras over ~20 opening cards takes <0.1 ms;
                        // run inline to avoid a Default dispatcher hop during cold-start Home paint.
                        state.copy(homeRows = recentlyAddedShows.withExtras(state.homeRows, loaded))
                    }

                    else -> {
                        withContext(WholphinDispatchers.Default) {
                            state.copy(homeRows = recentlyAddedShows.withExtras(state.homeRows, loaded))
                        }
                    }
                }
            }.stateIn(viewModelScope, SharingStarted.Eagerly, HomeState.EMPTY)

        init {
            // Each time Home's rows change, load what Recently Added TV Shows' new cards are missing
            viewModelScope.launch {
                _state.collect { recentlyAddedShows.request(viewModelScope, serverRepository.currentUser?.id, it.homeRows) }
            }
        }

        /** Serializes Home loads with the kids Home's row updates, so rows land at the index they were fetched for */
        private val loadMutex = Mutex()

        /** The load or kids Home update holding [loadMutex], cancelled with its row requests when the session moves on */
        @Volatile
        private var running: Job? = null

        /** The settings the running load took, before it shows them; the watcher checks them like the shown ones */
        @Volatile
        private var loadingSettings: HomePageResolvedSettings? = null

        private var settingsWatch: Job? = null
        private var returnRefresh: Job? = null
        private var prewarmJob: Job? = null
        private var watchingRecheck: Job? = null

        /**
         * Entering Home.
         *
         * @param reload false when it is only being returned to: an adult's Home that finished loading moments ago,
         * with nothing changed since, is then left as it is ([unchangedLoad]). True after something Home itself did
         */
        fun init(reload: Boolean = false) {
            cancelReturnRefresh()
            watchSettings()
            // Entering Home: the kids Home refreshes its rows in place (the collection list throttled)
            homeSettingsService.refreshKidHome()
            requestLoad(always = reload)
        }

        /**
         * Back often leads straight to a different title. A fresh, unchanged adult Home returns synchronously
         * in 0 ms without launching a coroutine. An expired unchanged adult Home waits briefly to give the next
         * click priority. Keep the normal session and settings watcher running.
         */
        internal fun onReturn(
            prefs: HomePagePreferences,
            now: Long = System.nanoTime(),
        ) {
            cancelReturnRefresh()
            val settings = homeSettingsService.currentSettings.value
            val last = unchangedLoad(state.value.generation, settings, prefs)
            val dto = serverRepository.currentUserDto
            val validAdult =
                PerfFeatures.home && running == null && last != null && settings.owner?.kid == false &&
                    homeSettingsService.isCurrent(settings) && dto != null && dto.id == settings.owner.userId &&
                    SavedHome.permitsSnapshot(dto.policy) && dto.policy == last.policy
            if (validAdult && now - last.finishedNanos in 0 until FRESH_FOR.inWholeNanoseconds) {
                watchSettings()
                return
            }
            if (!validAdult) {
                init()
                return
            }
            PerfTrace.stage("home_return_wait")
            returnRefresh =
                viewModelScope.launch {
                    delay(1_200L)
                    returnRefresh = null
                    if (loaded === last && running == null && homeSettingsService.isCurrent(settings)) init(reload = true)
                }
        }

        internal fun cancelReturnRefresh() {
            returnRefresh?.cancel()
            returnRefresh = null
        }

        private fun requestLoad(always: Boolean = true) {
            reloadOnReconnect?.cancel()
            reloadOnReconnect = null
            viewModelScope.launchIO {
                exclusive { load(it, always) }
            }
        }

        /** Speed plan step 16 (2026-11): the adult load that last finished, and what it was a load of */
        private class Loaded(
            val generation: Long,
            val settings: HomePageResolvedSettings,
            val prefs: HomePagePreferences,
            val policy: UserPolicy?,
            /** [HomeFreshness.mark] when the load began */
            val changes: Long,
            val finishedNanos: Long,
        )

        @Volatile
        private var loaded: Loaded? = null

        /** Nothing affecting the rows has changed since this successful load began. */
        private fun unchangedLoad(
            generation: Long,
            settings: HomePageResolvedSettings,
            prefs: HomePagePreferences,
        ): Loaded? {
            val last = loaded ?: return null
            val shown = state.value
            return if (shown.loadingState == LoadingState.Success &&
                shown.refreshState == LoadingState.Success &&
                // A row that failed is asked for again on every return, as before
                shown.homeRows.none { it is HomeRowLoadingState.Error } &&
                shown.generation == generation &&
                last.generation == generation &&
                shown.settings == settings &&
                last.settings == settings &&
                last.prefs == prefs &&
                last.changes == HomeFreshness.mark()
            ) {
                last
            } else {
                null
            }
        }

        /** The load waiting for the network to come back after a failed one */
        @Volatile
        private var reloadOnReconnect: Job? = null

        /** Owner 2026-10-25: a load that failed (eg the Shield just woke, its network not back yet) runs again once it is */
        private fun reloadWhenOnline(mark: Long) {
            reloadOnReconnect?.cancel()
            reloadOnReconnect =
                viewModelScope.launchIO {
                    networkAvailability.awaitComebackSince(mark)
                    Timber.i("Network is back, loading Home again")
                    requestLoad()
                }
        }

        /** Try again on Home's error page */
        fun retry() = requestLoad()

        /** Runs [block] under [loadMutex] for the generation current then, as the [running] job */
        private suspend fun exclusive(block: suspend (generation: Long) -> Unit) {
            loadMutex.withLock {
                running = currentCoroutineContext().job
                try {
                    block(state.value.generation)
                } finally {
                    running = null
                    loadingSettings = null
                }
            }
        }

        /**
         * Kid content rules (PR #97 review round 2): [block]'s state, only while [generation] is still Home's and the
         * settings it was made for are still the session's. False when it was dropped.
         */
        private fun update(
            generation: Long,
            settings: HomePageResolvedSettings,
            block: (HomeState) -> HomeState,
        ): Boolean {
            var applied = false
            _state.update {
                applied = it.generation == generation && homeSettingsService.isCurrent(settings)
                if (applied) block(it) else it
            }
            return applied
        }

        /** Synchronous fast path when [HomeSettingsService.currentSettings] is already current for the session. */
        private fun immediateSession(): Pair<HomePageResolvedSettings, UserDto>? {
            val settings = homeSettingsService.currentSettings.value
            val userDto = serverRepository.currentUserDto ?: return null
            val owner = settings.owner
            if (!homeSettingsService.isCurrent(settings) || (owner != null && owner.userId != userDto.id)) return null
            loadingSettings = settings
            return if (homeSettingsService.isCurrent(settings)) settings to userDto else null
        }

        /**
         * Settings for the session as it is now, with that session's user. Waits while there are none (eg a restored
         * process before the listener loads them), and marks them as [loadingSettings] while they are still current.
         */
        private suspend fun currentSession(includeOpening: Boolean = true): Pair<HomePageResolvedSettings, UserDto> {
            immediateSession()?.let { return it }
            val updates = if (includeOpening) homeSettingsService.openingUpdates else homeSettingsService.settingsUpdates
            while (true) {
                val (settings, userDto) =
                    updates
                        .mapNotNull { settings ->
                            val userDto = serverRepository.currentUserDto
                            val owner = settings.owner
                            if (userDto != null && homeSettingsService.isCurrent(settings) &&
                                (owner == null || owner.userId == userDto.id)
                            ) {
                                settings to userDto
                            } else {
                                null
                            }
                        }.first()
                loadingSettings = settings
                // A session change from here on finds them in loadingSettings; one before, and they're taken again
                if (homeSettingsService.isCurrent(settings)) return settings to userDto
            }
        }

        private class HomeInputs(
            val settings: HomePageResolvedSettings,
            val user: UserDto,
            val preferences: HomePagePreferences? = null,
            val saved: SavedHome.Saved? = null,
            val readStarted: Boolean = false,
        )

        /**
         * Start only from an already published adult session, never the last profile in preferences.
         * The settings listener checks the saved profile while the snapshot decodes.
         * A switch during either wait invalidates the candidate, even a switch back to the same user.
         */
        private suspend fun homeInputs(trace: Long?): HomeInputs {
            val epoch = serverRepository.sessionEpoch.value
            val user = serverRepository.currentUser
            val dtoAtStart = serverRepository.currentUserDto
            val canReadSaved =
                PerfFeatures.home && user != null && !isKidOrUnknown(user) && dtoAtStart != null && dtoAtStart.id == user.id &&
                    SavedHome.permitsSnapshot(dtoAtStart.policy) && state.value.loadingState != LoadingState.Success
            // When HomeSettingsService already has current settings ready, skip extra Flow.combine and async hops.
            immediateSession()?.let { (settings, dto) ->
                PerfTrace.stage("home_wait_settings", trace)
                if (settings.owner?.kid == true) {
                    return HomeInputs(settings, dto)
                }
                PerfTrace.stage("home_preferences_start", trace)
                val prefs = preferences.data.first().homePagePreferences
                PerfTrace.stage("home_preferences_ready", trace)
                val eligible = canReadSaved && !settings.awaitingLibraries && settings.owner?.epoch == epoch
                val saved =
                    if (eligible && user != null) {
                        try {
                            if (savedHome.adultSession() && serverRepository.sessionEpoch.value == epoch) {
                                savedHome.openingCandidate(user, epoch, trace)?.takeIf { homeSettingsService.isCurrent(settings) }
                            } else {
                                null
                            }
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            Timber.w(ex, "Home snapshot unavailable")
                            null
                        }
                    } else {
                        null
                    }
                return HomeInputs(settings, dto, prefs, saved, readStarted = eligible)
            }
            return coroutineScope {
                val candidate =
                    if (canReadSaved && user != null) {
                        async(WholphinDispatchers.IO) {
                            try {
                                if (savedHome.adultSession() && serverRepository.sessionEpoch.value == epoch) {
                                    savedHome.openingCandidate(user, epoch, trace)
                                } else {
                                    null
                                }
                            } catch (ex: CancellationException) {
                                throw ex
                            } catch (ex: Exception) {
                                Timber.w(ex, "Home snapshot unavailable")
                                null
                            }
                        }
                    } else {
                        null
                    }
                PerfTrace.stage("home_wait_settings", trace)
                val (settings, dto) = withTimeoutOrNull(SESSION_WAIT) { currentSession() } ?: throw HomeSessionTimeout()
                if (settings.owner?.kid == true) {
                    candidate?.cancel()
                    return@coroutineScope HomeInputs(settings, dto)
                }
                // A provisional layout cannot validate a snapshot. Start its independent live rows now.
                if (settings.awaitingLibraries || settings.owner?.epoch != epoch) candidate?.cancel()
                // HomePagePreferences is entirely device-local. Read the current value after settings
                // settle, without subscribing to the profile's Room flow a second time.
                PerfTrace.stage("home_preferences_start", trace)
                val prefs = preferences.data.first().homePagePreferences
                PerfTrace.stage("home_preferences_ready", trace)
                val saved =
                    if (!settings.awaitingLibraries && settings.owner?.epoch == epoch) {
                        candidate?.await()?.takeIf { homeSettingsService.isCurrent(settings) }
                    } else {
                        null
                    }
                HomeInputs(settings, dto, prefs, saved, readStarted = candidate != null)
            }
        }

        private suspend fun load(
            generation: Long,
            always: Boolean,
        ) {
            Timber.d("init HomeViewModel")
            val mark = networkAvailability.mark()
            val changes = HomeFreshness.mark()
            var savedRowsJob: Job? = null
            var deferredShows = false
            try {
                val trace = PerfTrace.token()
                val inputs = homeInputs(trace)
                val settings = inputs.settings
                val userDto = inputs.user
                if (settings.owner?.kid == true) {
                    // A kid's profile never has an adult's saved Home or library rows, eg one left from before it was made a kid's
                    serverRepository.currentUser?.takeIf { it.id == userDto.id }?.let {
                        savedHome.delete(it.serverId, it.id)
                        savedLibraryRows.get().purgeUser(it.serverId, it.id)
                    }
                    networkAvailability.awaitConnected()
                    followKidHome(generation, settings, userDto)
                    return
                }
                val prefs = requireNotNull(inputs.preferences)
                // Adults only: a kids Home went its own way just above, exactly as before
                val last = if (always) null else unchangedLoad(generation, settings, prefs)
                if (last != null && last.policy == userDto.policy &&
                    System.nanoTime() - last.finishedNanos < FRESH_FOR.inWholeNanoseconds
                ) {
                    Timber.i("Home was loaded moments ago and nothing has changed since: not reloading")
                    return
                }
                // Speed plan step 17 (2026-11): with nothing of this Home on screen yet, show it as it was last time
                // and let the load below refresh the rows in place, as it does when Home is returned to
                val layout =
                    if (!settings.awaitingLibraries && (inputs.saved != null || !inputs.readStarted)) {
                        SavedHome.layoutKey(settings, prefs, userDto.policy)
                    } else {
                        null
                    }
                val painted = layout != null && showSavedHome(generation, settings, userDto, layout, inputs, trace)
                if (!painted) inputs.saved?.deferredRows = null
                val trip = NavTiming.current()
                if (painted) {
                    NavTiming.mark("saved Home ready", of = trip)
                    PerfTrace.stage(if (inputs.saved?.deferredRows != null) "home_cache_preview" else "home_cache_full", trace)
                }
                val state = state.value

                // Refreshing if a load has already occurred and the rows haven't significantly changed
                val refresh =
                    state.loadingState == LoadingState.Success && state.settings == settings
                Timber.v(
                    "refresh=%s, state.loadingState=%s, %s rows",
                    refresh,
                    state.loadingState,
                    settings.rows.size,
                )
                val started =
                    update(generation, settings) {
                        it.copy(
                            loadingState = if (refresh) LoadingState.Success else LoadingState.Loading,
                            refreshState = LoadingState.Loading,
                            settings = settings,
                            libraries = if (refresh) it.libraries else emptyList(),
                            homeRows =
                                if (refresh) {
                                    it.homeRows
                                } else {
                                    settings.rows.map { row -> HomeRowLoadingState.Pending(row.title) }
                                },
                        )
                    }
                if (!started) return

                // A fully refreshed screen never waits for an obsolete disk decode. A late decode can
                // fill pending positions only while this load still owns them.
                val preview = inputs.saved
                if (painted && preview?.deferredRows != null) {
                    savedRowsJob =
                        viewModelScope.launch(WholphinDispatchers.IO) {
                            finishSavedHome(generation, settings, userDto, layout, preview, trace)
                        }
                    // Release the retained file even if this job gets cancelled before its first instruction.
                    savedRowsJob.invokeOnCompletion { synchronized(preview) { preview.deferredRows = null } }
                }
                deferredShows = true
                recentlyAddedShows.setDeferLoading(true)
                val semaphore = Semaphore(8)
                val wake = HomeWakeRetry(networkAvailability)
                val networkFailure = AtomicReference<Throwable?>(null)
                // A slow library lookup or lower row must not hold up rows that need neither.
                val (completeSettings, libraries) =
                    coroutineScope {
                        // The local remainder is available even if the TV's network is still waking up.
                        networkAvailability.awaitConnected()
                        val libraryRead =
                            async(WholphinDispatchers.IO) {
                                try {
                                    wake.read { navDrawerService.getAllUserLibraries(userDto.id) }.also { list ->
                                        update(generation, settings) { it.copy(libraries = list) }
                                    }
                                } catch (ex: CancellationException) {
                                    throw ex
                                } catch (ex: Exception) {
                                    if (ex.isStaleSession()) throw ex
                                    Timber.w(ex, "Home libraries unavailable, keeping independent rows")
                                    if (ex.isNetworkFailure()) networkFailure.compareAndSet(null, ex)
                                    emptyList()
                                }
                            }

                        fun loadRow(
                            index: Int,
                            row: HomeRowConfigDisplay,
                        ) {
                            launch(WholphinDispatchers.IO) {
                                val config = row.config
                                val independent =
                                    isWatchingRow(config) || StreamingCollections.isStreamingRow(config) ||
                                        config is HomeRowConfig.JustWatch || config is HomeRowConfig.RecentlyAddedCombined
                                val list = if (independent) emptyList() else libraryRead.await()
                                val result =
                                    semaphore.withPermit {
                                        fetchRow(row, prefs, userDto, list, refresh && !painted, wake)
                                    }
                                val failure = (result as? HomeRowLoadingState.Error)?.exception?.takeIf { it.isNetworkFailure() }
                                if (failure != null) networkFailure.compareAndSet(null, failure)
                                val usable = result is HomeRowLoadingState.Success && result.items.isNotEmpty()
                                if (!update(generation, settings) { state ->
                                        // A failed read says nothing about the items already verified for this session.
                                        val previous = state.homeRows[index]
                                        if (failure != null && previous is HomeRowLoadingState.Success) {
                                            return@update state
                                        }
                                        state.copy(
                                            loadingState = if (usable) LoadingState.Success else state.loadingState,
                                            homeRows = state.homeRows.toMutableList().apply { set(index, result) },
                                        )
                                    }
                                ) {
                                    return@launch
                                }
                                if (usable) NavTiming.mark("Home row ready", of = trip, once = true)
                                if (result is HomeRowLoadingState.Success && result.items.isNotEmpty() &&
                                    (config is HomeRowConfig.ContinueWatchingCombined || config is HomeRowConfig.ContinueWatching)
                                ) {
                                    val available = libraryRead.await()
                                    if (available.isEmpty()) return@launch
                                    val cards =
                                        try {
                                            homeSettingsService.resolveItemLibraries(result.items.filterNotNull(), userDto.id, available)
                                        } catch (ex: CancellationException) {
                                            throw ex
                                        } catch (ex: Exception) {
                                            if (ex.isStaleSession()) throw ex
                                            Timber.w(ex, "Home labels unavailable")
                                            return@launch
                                        }
                                    update(generation, settings) { state ->
                                        if (state.homeRows.getOrNull(index) !== result) {
                                            state
                                        } else {
                                            state.copy(
                                                homeRows = state.homeRows.toMutableList().apply { set(index, result.copy(items = cards)) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        settings.rows.forEachIndexed(::loadRow)
                        val complete =
                            if (settings.awaitingLibraries) {
                                // The first rows are already live. A slow views query must still be able to complete
                                // this page after the initial settings deadline. A profile change cancels this load.
                                val full = currentSession(includeOpening = false).first
                                // Never splice an answer from another profile, epoch or layout onto these live rows.
                                if (full.owner != settings.owner || full.rows.take(settings.rows.size) != settings.rows) {
                                    throw HomeSessionTimeout()
                                }
                                val rest = full.rows.drop(settings.rows.size)
                                if (update(generation, full) { current ->
                                        current.copy(
                                            settings = full,
                                            homeRows = current.homeRows + rest.map { HomeRowLoadingState.Pending(it.title) },
                                        )
                                    }
                                ) {
                                    rest.forEachIndexed { index, row -> loadRow(settings.rows.size + index, row) }
                                }
                                full
                            } else {
                                settings
                            }
                        complete to libraryRead.await()
                    }
                val offline = networkFailure.get()
                val finished =
                    update(generation, completeSettings) { state ->
                        val failure = state.homeRows.filterIsInstance<HomeRowLoadingState.Error>().firstOrNull()
                        val empty = state.homeRows.none { it is HomeRowLoadingState.Success && it.items.isNotEmpty() }
                        state.copy(
                            loadingState =
                                when {
                                    !empty -> LoadingState.Success
                                    failure != null -> LoadingState.Error(failure.message, failure.exception)
                                    offline != null -> LoadingState.Error(offline)
                                    else -> LoadingState.Success
                                },
                            refreshState = if (offline == null) LoadingState.Success else LoadingState.Error(offline),
                        )
                    }
                if (!finished) return
                if (offline != null) {
                    // Do not mark a partial refresh fresh or write it over the saved Home.
                    reloadWhenOnline(mark)
                    return
                }
                NavTiming.mark("Home refresh complete", of = trip)
                if (deferredShows) {
                    deferredShows = false
                    recentlyAddedShows.setDeferLoading(false)
                }
                Timber.d("Home page load complete")
                loaded = Loaded(generation, completeSettings, prefs, userDto.policy, changes, System.nanoTime())
                val completeLayout = layout ?: SavedHome.layoutKey(completeSettings, prefs, userDto.policy)
                saveHome(generation, completeSettings, userDto, completeLayout, libraries)
                prefetchStreamingCollections(userDto.id)
                recheckWatchingOrder(generation, completeSettings, prefs, userDto, libraries)
                prewarmAfterHome(generation, completeSettings, userDto, libraries, prefs)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.e(ex, "Exception during home page loading")
                _state.update {
                    when {
                        it.generation != generation -> {
                            it
                        }

                        it.loadingState == LoadingState.Success -> {
                            if (!ex.isStaleSession()) showToast(context, "Error refreshing home: ${ex.localizedMessage}")
                            it.copy(refreshState = LoadingState.Error(ex))
                        }

                        else -> {
                            it.copy(loadingState = LoadingState.Error(ex))
                        }
                    }
                }
                if (state.value.generation == generation && ex.isNetworkFailure()) reloadWhenOnline(mark)
            } finally {
                if (deferredShows) recentlyAddedShows.setDeferLoading(false)
                savedRowsJob?.cancel()
            }
        }

        /**
         * After an app start, the combined Continue Watching is ordered by dates saved on this TV. Ask the server for
         * them in the background, and load the row again, in place, only if one changed (eg played on a phone).
         */
        private fun recheckWatchingOrder(
            generation: Long,
            settings: HomePageResolvedSettings,
            prefs: HomePagePreferences,
            userDto: UserDto,
            libraries: List<Library>,
        ) {
            val index = settings.rows.indexOfFirst { it.config is HomeRowConfig.ContinueWatchingCombined }
            if (index < 0) return
            watchingRecheck?.cancel()
            watchingRecheck =
                viewModelScope.launchIO {
                    try {
                        if (!datePlayedService.recheckSaved()) return@launchIO
                        val shown = state.value.homeRows.getOrNull(index) ?: return@launchIO
                        val row =
                            homeSettingsService.fetchDataForRow(
                                row = settings.rows[index].config,
                                scope = viewModelScope,
                                prefs = prefs,
                                userDto = userDto,
                                libraries = libraries,
                                isRefresh = true,
                            )
                        if (row !is HomeRowLoadingState.Success) return@launchIO
                        update(generation, settings) {
                            // A load since then already has the new order
                            if (it.homeRows.getOrNull(index) !== shown) {
                                it
                            } else {
                                it.copy(homeRows = it.homeRows.toMutableList().apply { set(index, row) })
                            }
                        }
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.w(ex, "Couldn't recheck the Continue Watching order")
                    }
                }
        }

        /**
         * Speed plan step 17: put the adult's saved Home on screen, if there is one for exactly this profile and
         * [layout] and nothing of this Home is showing yet. True when it was shown. Through [update], so only under
         * [generation] and while [settings] are still the session's.
         */
        private suspend fun showSavedHome(
            generation: Long,
            settings: HomePageResolvedSettings,
            userDto: UserDto,
            layout: String,
            inputs: HomeInputs,
            trace: Long?,
        ): Boolean {
            val shown = state.value
            if (shown.loadingState == LoadingState.Success && shown.settings == settings) return false
            return try {
                val user = serverRepository.currentUser?.takeIf { it.id == userDto.id } ?: return false
                if (!SavedHome.permitsSnapshot(userDto.policy) || serverRepository.currentUserDto?.policy != userDto.policy) return false
                if (isKidOrUnknown(user) || !savedHome.adultSession() || !homeSettingsService.isCurrent(settings)) return false
                // Restoration can publish the verified profile after the speculative read window.
                // Read once in that case. A rejected candidate must never be retried for a new session.
                val saved = (if (inputs.readStarted) inputs.saved else savedHome.read(user, layout)) ?: return false
                val rows = savedHome.matchingRows(saved, user, layout, settings.rows.size) ?: return false
                PerfTrace.stage("home_saved_rows_built", trace)
                if (!savedHome.isCurrentCopy(saved) || serverRepository.currentUserDto?.policy != userDto.policy) return false
                update(generation, settings) {
                    it.copy(
                        loadingState = LoadingState.Success,
                        refreshState = LoadingState.Loading,
                        settings = settings,
                        libraries = saved.libraries,
                        homeRows = rows,
                    )
                }.also { applied ->
                    if (applied) {
                        Timber.i("Home: showing the saved copy while the rows load")
                        if (!saved.postersPreloaded) preloadOpeningPosters(rows)
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Couldn't show the saved Home")
                false
            }
        }

        /** Keep the focused row and every live result, including live errors and empty rows. */
        private suspend fun finishSavedHome(
            generation: Long,
            settings: HomePageResolvedSettings,
            userDto: UserDto,
            layout: String,
            preview: SavedHome.Saved,
            trace: Long?,
        ) {
            try {
                val user = serverRepository.currentUser?.takeIf { it.id == userDto.id } ?: return

                fun current() =
                    homeSettingsService.isCurrent(settings) && state.value.generation == generation &&
                        serverRepository.currentUser == user &&
                        serverRepository.currentUserDto?.let { it.id == user.id && it.policy == userDto.policy } == true &&
                        savedHome.isCurrentCopy(preview)

                fun needed() = current() && state.value.homeRows.any { it is HomeRowLoadingState.Pending }
                if (isKidOrUnknown(user) || !SavedHome.permitsSnapshot(userDto.policy) || !needed() ||
                    !savedHome.adultSession() || !needed()
                ) {
                    return
                }
                val rows = savedHome.remainingRows(preview, user, layout, settings.rows.size) ?: return
                currentCoroutineContext().ensureActive()
                if (!needed() || !savedHome.adultSession() || !needed()) return
                update(generation, settings) { shown ->
                    if (shown.settings != settings || shown.homeRows.size != rows.size) return@update shown
                    shown.copy(
                        homeRows =
                            shown.homeRows.mapIndexed { index, row ->
                                if (row is HomeRowLoadingState.Pending) rows[index] else row
                            },
                    )
                }
                PerfTrace.stage("home_cache_remaining", trace)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Home snapshot remainder unavailable")
            }
        }

        /** A posted bind or a replay of [shown] may run after invalidation but before the next rendered state. */
        internal fun canShow(state: HomeState): Boolean =
            state.generation == this.state.value.generation && homeSettingsService.isCurrent(state.settings)

        /** Save completed rows after the adult Home refresh settles. */
        private suspend fun saveHome(
            generation: Long,
            settings: HomePageResolvedSettings,
            userDto: UserDto,
            layout: String,
            libraries: List<Library>,
        ) {
            try {
                val shown = state.value
                if (shown.generation != generation || shown.settings != settings ||
                    shown.loadingState != LoadingState.Success || shown.refreshState != LoadingState.Success
                ) {
                    return
                }
                val user = serverRepository.currentUser?.takeIf { it.id == userDto.id } ?: return
                if (isKidOrUnknown(user) || !SavedHome.permitsSnapshot(userDto.policy) ||
                    serverRepository.currentUserDto?.policy != userDto.policy || !savedHome.adultSession()
                ) {
                    return
                }
                val owner = settings.owner
                val policy = userDto.policy
                if (PerfFeatures.search && owner != null && !owner.kid && owner.userId == user.id && policy != null) {
                    viewModelScope.launchIO {
                        searchIndex.get().prepare(SearchProfile(owner.epoch, user.serverId, user.id), policy)
                    }
                }
                val rows = savedHome.readyRows(shown.homeRows)?.takeIf { it.size == settings.rows.size } ?: return
                savedHome.write(
                    SavedHome.Saved(
                        serverId = user.serverId.toString(),
                        userId = user.id.toString(),
                        profileRowId = user.rowId,
                        layout = layout,
                        savedAt = System.currentTimeMillis(),
                        libraries = libraries,
                        rows = rows,
                    ),
                ) {
                    // Still this session's Home, and still this profile
                    state.value.generation == generation && homeSettingsService.isCurrent(settings) &&
                        serverRepository.currentUserDto?.policy == userDto.policy &&
                        serverRepository.currentUser?.let { it.serverId == user.serverId && it.id == user.id && it.rowId == user.rowId } ==
                        true
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Couldn't save Home")
            }
        }

        private suspend fun fetchRow(
            row: HomeRowConfigDisplay,
            prefs: HomePagePreferences,
            userDto: UserDto,
            libraries: List<Library>,
            refresh: Boolean,
            wake: HomeWakeRetry,
        ): HomeRowLoadingState {
            Timber.v("Fetching row: %s", row)
            return try {
                wake.read {
                    homeSettingsService.fetchDataForRow(
                        row = row.config,
                        scope = viewModelScope,
                        prefs = prefs,
                        userDto = userDto,
                        libraries = libraries,
                        limit = prefs.maxItemsPerRow,
                        isRefresh = refresh,
                        deferLabels = true,
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: InvalidStatusException) {
                if (ex.status == 404) {
                    Timber.w(ex, "404 on row %s", row)
                    HomeRowLoadingState.Success(
                        row.title,
                        emptyList(),
                    )
                } else {
                    Timber.e(
                        ex,
                        "Error %s on row %s",
                        ex.status,
                        row,
                    )
                    HomeRowLoadingState.Error(
                        row.title,
                        exception = ex,
                    )
                }
            } catch (ex: Exception) {
                Timber.e(ex, "Error on row %s", row)
                HomeRowLoadingState.Error(
                    row.title,
                    exception = ex,
                )
            }
        }

        /**
         * Kid content rules (PR #97 review rounds 1 and 2): as soon as what Home shows, or what its running load took,
         * stops being for the session (a policy refresh made the profile a kid, another profile, a new epoch), Home
         * drops it, cancels that load and its row requests, and loads again under a new generation. A kids Home also
         * takes its collection rows as they're found, and later additions and removals, keeping the rows it has.
         */
        private fun watchSettings() {
            if (settingsWatch != null) return
            settingsWatch =
                viewModelScope.launchIO {
                    homeSettingsService.settingsUpdates.collect { settings ->
                        val shown = state.value.settings
                        val inUse =
                            listOfNotNull(loadingSettings, kidFollowing, shown.takeIf { it != HomePageResolvedSettings.EMPTY })
                        if (inUse.any { !homeSettingsService.isCurrent(it) }) {
                            Timber.i("Kid content rules: Home settings are for an earlier session, reloading")
                            invalidate()
                            requestLoad()
                        } else if (state.value.loadingState is LoadingState.Error && running == null &&
                            homeSettingsService.isCurrent(settings)
                        ) {
                            // Review round 3: a load that gave up waiting (or failed) tries again once settings arrive
                            requestLoad()
                        }
                    }
                }
        }

        /** A new generation: nothing shown, and whatever was loading for the old one stops */
        private fun invalidate() {
            _state.update { HomeState.EMPTY.copy(loadingState = LoadingState.Loading, generation = it.generation + 1) }
            loadingSettings = null
            loaded = null
            running?.cancel()
            prewarmJob?.cancel()
            prewarmJob = null
            watchingRecheck?.cancel()
            watchingRecheck = null
            recentlyAddedShows.setDeferLoading(false)
            kidFollowing = null
            kidJob?.cancel()
        }

        /** The kids Home being shown ([followKidHome]), and its job */
        @Volatile
        private var kidFollowing: HomePageResolvedSettings? = null
        private var kidJob: Job? = null
        private var kidGeneration: Long? = null

        /**
         * A kids Home (owner, 2026-10-23: kids Home speed): its rows come from [HomeSettingsService.kidHome] as they
         * arrive (saved ones first, then fetched ones in place), already loading while the loading picture shows.
         * The loading picture stays until a row has something to show, or everything has loaded, so the page is
         * never just the side menu. Only under [generation] and while [settings]'s owner is the session.
         */
        private fun followKidHome(
            generation: Long,
            settings: HomePageResolvedSettings,
            userDto: UserDto,
        ) {
            val owner = settings.owner ?: return
            if (kidJob?.isActive == true && kidFollowing?.owner == owner && kidGeneration == generation) return
            kidJob?.cancel()
            kidFollowing = settings
            kidGeneration = generation
            // Review round 1 (PR #98): every kids Home write checks the generation and the session inside the update
            update(generation, settings) {
                if (it.settings.owner == owner) {
                    it
                } else {
                    it.copy(settings = settings, homeRows = settings.rows.map { row -> HomeRowLoadingState.Pending(row.title) })
                }
            }
            kidJob =
                viewModelScope.launchIO {
                    launch {
                        val libraries =
                            try {
                                navDrawerService.getAllUserLibraries(userDto.id)
                            } catch (ex: CancellationException) {
                                throw ex
                            } catch (ex: Exception) {
                                Timber.w(ex, "Kids Home: libraries")
                                emptyList()
                            }
                        update(generation, settings) { it.copy(libraries = libraries) }
                    }
                    combine(homeSettingsService.currentSettings, homeSettingsService.kidHome) { current, content -> current to content }
                        .collect { (current, content) ->
                            if (current.owner != owner || !homeSettingsService.isCurrent(current)) return@collect
                            val rows = content?.takeIf { it.owner == owner } ?: KidHomeContent(owner)
                            val homeRows = current.rows.map { rows.rows[it.config] ?: HomeRowLoadingState.Pending(it.title) }
                            val hasContent = rows.hasContent(current)
                            // Something to show, or nothing more coming, or the watchdog / a failure says why not
                            // The top row with content known (not just any row: they arrive in any order), or nothing more
                            // coming, or the watchdog / a failure says why not
                            val ready = rows.topRowSettled(current) || rows.loaded || rows.failed != null
                            var firstShown = false
                            update(generation, current) {
                                val shown = ready || it.loadingState == LoadingState.Success
                                firstShown = shown && it.loadingState != LoadingState.Success
                                val failed = rows.failed
                                it.copy(
                                    settings = current,
                                    homeRows = homeRows,
                                    loadingState =
                                        when {
                                            // A load that ended early with nothing to show says why
                                            failed != null && !hasContent && it.loadingState != LoadingState.Success -> {
                                                LoadingState.Error(failed)
                                            }

                                            shown -> {
                                                LoadingState.Success
                                            }

                                            else -> {
                                                LoadingState.Loading
                                            }
                                        },
                                    refreshState = if (rows.loaded) LoadingState.Success else LoadingState.Loading,
                                )
                            }
                            if (firstShown) HomeTiming.mark(owner.userId, "kids Home first content shown")
                            if (rows.loaded) HomeTiming.mark(owner.userId, "kids Home all rows shown")
                        }
                }
        }

        fun setWatched(
            itemId: UUID,
            played: Boolean,
        ) = viewModelScope.launch(ExceptionHandler() + WholphinDispatchers.IO) {
            favoriteWatchManager.setWatched(itemId, played)
            withContext(WholphinDispatchers.Main) {
                init(reload = true)
            }
        }

        fun setFavorite(
            itemId: UUID,
            favorite: Boolean,
        ) = viewModelScope.launch(ExceptionHandler() + WholphinDispatchers.IO) {
            favoriteWatchManager.setFavorite(itemId, favorite)
            withContext(WholphinDispatchers.Main) {
                init(reload = true)
            }
        }

        fun updateBackdrop(item: BaseItem) {
            viewModelScope.launchIO {
                backdropService.submitHome(item)
            }
        }

        fun deleteItem(
            position: RowColumn,
            item: BaseItem,
        ) {
            deleteItem(context, mediaManagementService, item) {
                viewModelScope.launchDefault {
                    val row = state.value.homeRows.getOrNull(position.row)
                    if (row is HomeRowLoadingState.Success) {
                        _state.update {
                            val newRow =
                                row.items.toMutableList().apply {
                                    removeAt(position.column)
                                }
                            it.copy(
                                homeRows =
                                    it.homeRows.toMutableList().apply {
                                        set(position.row, row.copy(items = newRow))
                                    },
                            )
                        }
                    }
                }
            }
        }

        /** Move a card within its row, e.g. while reordering Streaming Services. */
        fun moveRowItem(
            rowIndex: Int,
            from: Int,
            to: Int,
        ) {
            _state.update { state ->
                val row = state.homeRows.getOrNull(rowIndex) as? HomeRowLoadingState.Success ?: return@update state
                if (from !in row.items.indices || to !in row.items.indices) return@update state
                val items = row.items.toMutableList().apply { add(to, removeAt(from)) }
                state.copy(homeRows = state.homeRows.toMutableList().apply { set(rowIndex, row.copy(items = items)) })
            }
        }

        /** Put a row's cards back, e.g. when a reorder is cancelled. */
        fun setRowItems(
            rowIndex: Int,
            items: List<BaseItem?>,
        ) {
            _state.update { state ->
                val row = state.homeRows.getOrNull(rowIndex) as? HomeRowLoadingState.Success ?: return@update state
                state.copy(homeRows = state.homeRows.toMutableList().apply { set(rowIndex, row.copy(items = items)) })
            }
        }

        /** Forget the member's Streaming Services order and reload, so the default order shows. */
        fun resetStreamingOrder(
            @Suppress("UNUSED_PARAMETER") rowIndex: Int,
        ) {
            viewModelScope.launchIO {
                serverRepository.currentUser?.id?.let { streamingOrderService.reset(it) }
                init(reload = true)
            }
        }

        /** Navigate on OK. Return true if this click also started the page's saved-list check. */
        internal fun openCollection(
            shown: HomeState,
            destination: Destination.MediaItem,
        ): Boolean {
            // Cancel any in-flight background Home refresh or prewarm immediately so the target
            // streaming collection doesn't contend with background row reloads on open or return.
            cancelReturnRefresh()
            prewarmJob?.cancel()
            prewarmJob = null
            if (shown.settings.owner?.kid != true && state.value.loadingState == LoadingState.Success) {
                running?.cancel()
            }
            // AppShell collects the stack on Dispatchers.Main. The click starts its navigation trace
            // synchronously, before that posted transaction creates the collection view model.
            navigationManager.navigateTo(destination)
            if (!PerfFeatures.streaming || BuildConfig.FLAVOR != "weaselfin") return false
            val tile = destination.openingCard ?: return false
            val owner = shown.settings.owner ?: return false
            if (owner.kid || destination.itemId != tile.id || !StreamingCollections.isStreamingCollection(tile.data) ||
                !canShow(shown) || serverRepository.sessionEpoch.value != owner.epoch
            ) {
                return false
            }
            val user = serverRepository.currentUser ?: return false
            val dto = serverRepository.currentUserDto ?: return false
            if (user.id != owner.userId || dto.id != user.id || isKidOrUnknown(user) ||
                user.maxParentalRating != null || user.accessToken.isNullOrBlank() || !SavedHome.permitsSnapshot(dto.policy) ||
                navigationManager.backStackFlow.value.lastOrNull() !== destination
            ) {
                return false
            }

            // The page takes its own handle on this same check. Only a deliberate open can
            // start it. Closing this handle on Back cannot cancel the page's own consumer.
            PerfTrace.stage("streaming_tile_clicked")
            val check = quickListService.opening(owner.userId, tile.id)
            viewModelScope
                .launch {
                    withTimeoutOrNull(StreamingQuickListService.OPEN_COUNT_FOR) {
                        combine(navigationManager.backStackFlow, serverRepository.sessionEpoch) { stack, epoch ->
                            epoch != owner.epoch || stack.lastOrNull() !== destination
                        }.first { it }
                    }
                }.invokeOnCompletion { check.close() }
            return true
        }

        internal fun prepareService(
            shown: HomeState,
            item: BaseItem,
        ) {
            if (PerfFeatures.benchmark && PerfTrace.controlServiceCache) return
            val owner = shown.settings.owner ?: return
            if (owner.kid || shown.refreshState != LoadingState.Success || !canShow(shown) ||
                !StreamingCollections.isStreamingCollection(item.data)
            ) {
                return
            }
            quickListService.prepareFocused(serverRepository, owner, item.id)
        }

        internal fun prevalidateStreamingTile(collectionId: UUID) {
            if (PerfTrace.controlServiceCache) return
            val shown = state.value
            val owner = shown.settings.owner ?: return
            if (owner.kid || shown.refreshState != LoadingState.Success || !canShow(shown)) return
            quickListService.prevalidateFocused(collectionId)
        }

        internal fun cancelStreamingPrevalidation() {
            quickListService.cancelPrevalidation()
        }

        /**
         * Post-verification Coil preload for the first 8-10 opening-row posters so they decode into RAM
         * while Home rows inflate and bind.
         */
        private fun preloadOpeningPosters(rows: List<HomeRowLoadingState>) {
            viewModelScope.launchIO {
                runCatching {
                    val density = context.resources?.displayMetrics?.density ?: return@launchIO
                    if (density <= 0f) return@launchIO
                    val loader = context.imageLoader
                    var enqueued = 0
                    for (row in rows) {
                        if (enqueued >= OPENING_PRELOAD_LIMIT) break
                        if (row !is HomeRowLoadingState.Success || row.items.isEmpty()) continue
                        val options = ApprovedHomeLayout.applyPresentation(row.viewOptions)
                        val heightPx = (options.heightDp * density).roundToInt()
                        if (heightPx <= 0) continue
                        for (item in row.items) {
                            if (enqueued >= OPENING_PRELOAD_LIMIT) break
                            if (item == null) continue
                            val episode = item.type == BaseItemKind.EPISODE
                            val ratio = if (episode) options.episodeAspectRatio.ratio else options.aspectRatio.ratio
                            val widthPx = (options.heightDp * ratio * density).roundToInt()
                            if (widthPx <= 0) continue
                            val imageType = if (episode) options.episodeImageType.imageType else options.imageType.imageType
                            val prefScale = if (episode) options.episodeContentScale else options.contentScale
                            val coilScale =
                                when (prefScale) {
                                    PrefContentScale.CROP, PrefContentScale.FILL -> Scale.FILL
                                    else -> Scale.FIT
                                }
                            val url =
                                item.imageUrlOverride
                                    ?: imageUrlService.getItemImageUrl(item, imageType, null, heightPx, options.useSeries)
                                    ?: continue
                            loader.enqueue(
                                ImageRequest
                                    .Builder(context)
                                    .data(url)
                                    .size(widthPx, heightPx)
                                    .scale(coilScale)
                                    .build(),
                            )
                            enqueued++
                        }
                    }
                }
            }
        }

        /**
         * After live adult Home settles (non-benchmark only), warm Collections, Library Recommended rows,
         * LibraryDisplayInfoCache, and RememberedTabService so the first drawer visit is instant.
         */
        private suspend fun prewarmAfterHome(
            generation: Long,
            settings: HomePageResolvedSettings,
            userDto: UserDto,
            libraries: List<Library>,
            prefs: HomePagePreferences,
        ) {
            if (PerfFeatures.benchmark || PerfTrace.controlServiceCache) return
            val owner = settings.owner ?: return
            if (owner.kid || !homeSettingsService.isCurrent(settings)) return
            val currentUser = serverRepository.current.value ?: return
            val user = currentUser.user
            if (user.id != userDto.id || isKidOrUnknown(user) || user.maxParentalRating != null ||
                !SavedHome.permitsSnapshot(userDto.policy) || serverRepository.currentUserDto?.policy != userDto.policy ||
                !savedHome.adultSession()
            ) {
                return
            }
            val allLibraries = libraries.ifEmpty { navDrawerService.state.value.allLibraries }
            prewarmJob?.cancel()
            prewarmJob =
                viewModelScope.launchIO {
                    val userRowId = user.rowId
                    val libIds = allLibraries.map { it.itemId.toString() }
                    launch { libraryDisplayInfoCache.warmUser(userRowId) }
                    launch { rememberedTabService.warmUser(userRowId, libIds) }
                    launch {
                        try {
                            homeSettingsService.prefetchJustWatchStreamingLists(userDto.id)
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            Timber.w(ex, "Streaming lists prefetch failed")
                        }
                    }
                    launch {
                        try {
                            val counts = homeSettingsService.refreshStreamingServicesChildCounts(userDto.id)
                            if (counts.isNotEmpty()) {
                                showLiveStreamingServices(generation, settings, userDto, libraries, prefs)
                                prefetchStreamingCollections(userDto.id, counts)
                            }
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            Timber.w(ex, "Streaming services child-count refresh failed")
                        }
                    }
                    allLibraries.firstOrNull { it.collectionType == CollectionType.BOXSETS }?.let { boxsets ->
                        savedCollections.get().prewarmAfterHome(this, currentUser, boxsets.itemId)
                    }
                    savedLibraryRows.get().prewarmAfterHome(this, currentUser, userDto, owner, allLibraries, prefs)
                    WatchlistViewModel.prewarmAfterHome(
                        scope = this,
                        context = context,
                        serverRepository = serverRepository,
                        libraryDisplayInfoCache = libraryDisplayInfoCache,
                        homeSettingsService = homeSettingsService,
                        imageUrlService = imageUrlService,
                        libraries = allLibraries,
                        user = user,
                        userDto = userDto,
                        epoch = owner.epoch,
                        adultSession = savedHome::adultSession,
                    )
                }
        }

        /** The member is moving a card in Streaming Services: its order is theirs until they are done. */
        @Volatile
        internal var reorderingServices = false

        /**
         * Home shows the services remembered from last time at once. Now that the server has answered with all of them,
         * show the new, rebuilt and emptied ones too: the row alone, in the member's own order, with nothing asked again.
         */
        private suspend fun showLiveStreamingServices(
            generation: Long,
            settings: HomePageResolvedSettings,
            userDto: UserDto,
            libraries: List<Library>,
            prefs: HomePagePreferences,
        ) {
            val index = settings.rows.indexOfFirst { StreamingCollections.isStreamingRow(it.config) }
            val shown = state.value.homeRows.getOrNull(index) as? HomeRowLoadingState.Success ?: return
            try {
                val live =
                    homeSettingsService.fetchDataForRow(
                        row = settings.rows[index].config,
                        scope = viewModelScope,
                        prefs = prefs,
                        userDto = userDto,
                        libraries = libraries,
                        limit = prefs.maxItemsPerRow,
                        isRefresh = true,
                        deferLabels = true,
                    ) as? HomeRowLoadingState.Success ?: return
                if (live.items.isEmpty() || live.items == shown.items) return
                update(generation, settings) { state ->
                    if (reorderingServices || state.homeRows.getOrNull(index) !== shown) {
                        state
                    } else {
                        state.copy(homeRows = state.homeRows.toMutableList().apply { set(index, live) })
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Couldn't update the streaming services shown")
            }
        }

        /** Save each streaming collection's titles in the background so opening one is instant. */
        private fun prefetchStreamingCollections(
            userId: UUID,
            expectedCounts: Map<UUID, Int> = emptyMap(),
        ) {
            if (PerfFeatures.benchmark && PerfTrace.controlServiceCache) return
            val current = state.value
            val index = current.settings.rows.indexOfFirst { StreamingCollections.isStreamingRow(it.config) }
            val row = current.homeRows.getOrNull(index) as? HomeRowLoadingState.Success ?: return
            val counts =
                if (expectedCounts.isNotEmpty()) {
                    expectedCounts
                } else {
                    row.items.mapNotNull { item -> item?.data?.childCount?.let { item.id to it } }.toMap()
                }
            quickListService.prefetchAll(userId, row.items.mapNotNull { it?.id }, counts)
        }

        /** Save the row's current order as the member's Streaming Services order. */
        fun saveStreamingOrder(rowIndex: Int) {
            val row = state.value.homeRows.getOrNull(rowIndex) as? HomeRowLoadingState.Success ?: return
            val ids = row.items.mapNotNull { it?.id }
            viewModelScope.launchIO {
                serverRepository.currentUser?.id?.let { streamingOrderService.save(it, ids) }
            }
        }

        fun canDelete(
            item: BaseItem,
            appPreferences: AppPreferences,
        ): Boolean = mediaManagementService.canDelete(item, appPreferences)

        fun removeFromNextUp(item: BaseItem) {
            if (item.type == BaseItemKind.EPISODE) {
                viewModelScope.launchDefault {
                    serverRepository.currentUser?.id?.let { userId ->
                        latestNextUpService.removeFromNextUp(userId, item)
                        init(reload = true)
                    }
                }
            } else {
                Timber.w("Item is not an episode %s", item.id)
            }
        }
    }

/**
 * Android may already report a default network while DNS is still waking up. One failed read
 * probes for recovery on behalf of this Home load. Other failures wait for it instead of
 * retrying every row together. Healthy reads still run in parallel.
 */
private class HomeWakeRetry(
    private val network: NetworkAvailability,
) {
    private val mutex = Mutex()
    private var recovered: Boolean? = null

    suspend fun <T> read(block: suspend () -> T): T {
        try {
            return block()
        } catch (first: Exception) {
            if (!first.canRetryOnWake()) throw first
            mutex.withLock {
                if (recovered == null) {
                    recovered = false
                    for (seconds in listOf(2, 4, 8)) {
                        if (!network.isConnected()) throw first // The reconnect listener handles an actual disconnect.
                        delay(seconds.seconds)
                        try {
                            return block().also { recovered = true }
                        } catch (ex: Exception) {
                            if (!ex.canRetryOnWake()) throw ex
                        }
                    }
                }
                if (recovered != true) throw first
            }
            return block()
        }
    }

    private fun Exception.canRetryOnWake(): Boolean =
        this !is CancellationException && !isStaleSession() && isNetworkFailure() &&
            generateSequence<Throwable>(this) { it.cause }.take(8).any { it is UnknownHostException || it is SocketException }
}

data class HomeState(
    val loadingState: LoadingState,
    val refreshState: LoadingState,
    val homeRows: List<HomeRowLoadingState>,
    val settings: HomePageResolvedSettings,
    val libraries: List<Library> = emptyList(),
    /** Kid content rules (PR #97 review round 2): goes up whenever what Home shows stops being for the session */
    val generation: Long = 0,
) {
    companion object {
        val EMPTY =
            HomeState(
                LoadingState.Pending,
                LoadingState.Pending,
                listOf(),
                HomePageResolvedSettings.EMPTY,
            )
    }
}

/**
 * Whether a row is a "is watching" type
 */
private fun isWatchingRow(row: HomeRowConfig) =
    row is HomeRowConfig.ContinueWatching ||
        row is HomeRowConfig.NextUp ||
        row is HomeRowConfig.ContinueWatchingCombined

/** How long a Home load waits for settings made for the session before it shows an error (review round 3) */
private val SESSION_WAIT = 30.seconds

/** How long after a finished load a return to Home, with nothing changed, leaves it as it is (speed plan step 16) */
private val FRESH_FOR = 30.seconds

private const val OPENING_PRELOAD_LIMIT = 10

/** No settings for the session arrived in [SESSION_WAIT]; Home shows an error and tries again when they do */
internal class HomeSessionTimeout : IllegalStateException("Home is still waiting for this profile. Please try again.")

/**
 * Stable keys for a kids Home's rows (PR #97 review round 2), so a collection row keeps its focus and scroll state
 * when rows are added or removed around it: a collection row by its collection, the two rows before them by place.
 * Null for any other Home, which keeps its positional rows.
 */
internal fun kidHomeRowKeys(settings: HomePageResolvedSettings): List<String>? {
    if (settings.owner?.kid != true) return null
    return settings.rows.mapIndexed { index, row ->
        (row.config as? HomeRowConfig.ByParent)?.parentId?.let { "collection:$it" } ?: "row:$index"
    }
}

/**
 * Kid content rules (PR #97 review rounds 2 and 3): a kids Home's focused row, by key. [onRows] says what to do when the
 * rows or their content change: follow the row to its new index, or, when it's gone, recover focus on the nearest row
 * with content. With none yet (eg the new rows are still loading) the target stays unresolved and the next content
 * change tries again.
 */
internal class KidRowFocus {
    sealed interface Action {
        data object None : Action

        data class Follow(
            val row: Int,
        ) : Action

        data class Recover(
            val row: Int,
        ) : Action
    }

    var focusedKey: String? = null
        private set

    /** The focused row is gone and no row could take focus yet */
    var unresolved = false
        private set

    fun onFocusedRow(
        row: Int,
        keys: List<String>,
    ) {
        keys.getOrNull(row)?.let {
            focusedKey = it
            unresolved = false
        }
    }

    fun onRows(
        keys: List<String>,
        currentRow: Int,
        hasContent: (Int) -> Boolean,
    ): Action {
        val key = focusedKey ?: return Action.None
        val index = keys.indexOf(key)
        if (index >= 0) return if (index != currentRow) Action.Follow(index) else Action.None
        val target = remapFocusedRow(key, currentRow, keys, hasContent)
        if (target == null) {
            unresolved = true
            return Action.None
        }
        focusedKey = keys[target]
        unresolved = false
        return Action.Recover(target)
    }
}

/**
 * Where the focused row [focusedKey] (at [focusedRow] before) is now in [keys]: its new index, or when it's gone, the
 * nearest row with content ([hasContent]) to where it was, the one now in its place first. Null if no row has content.
 */
internal fun remapFocusedRow(
    focusedKey: String,
    focusedRow: Int,
    keys: List<String>,
    hasContent: (Int) -> Boolean,
): Int? {
    val index = keys.indexOf(focusedKey)
    if (index >= 0) return index
    if (keys.isEmpty()) return null
    val start = focusedRow.coerceIn(0, keys.lastIndex)
    for (distance in 0..keys.size) {
        listOf(start + distance, start - distance - 1)
            .firstOrNull { it in keys.indices && hasContent(it) }
            ?.let { return it }
    }
    return null
}
