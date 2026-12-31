package com.github.damontecres.wholphin.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.datastore.core.DataStore
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.model.JellyfinServer
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.JellyfinUserPreferences
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.kids.KidProtectionStore
import com.github.damontecres.wholphin.kids.PinRemoval
import com.github.damontecres.wholphin.kids.ProfileCeiling
import com.github.damontecres.wholphin.kids.ProfileKind
import com.github.damontecres.wholphin.kids.profileCeiling
import com.github.damontecres.wholphin.kids.profileKind
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.KidHomeCache
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.services.SavedCollections
import com.github.damontecres.wholphin.services.SavedHome
import com.github.damontecres.wholphin.services.SavedLibraryRows
import com.github.damontecres.wholphin.services.StreamingServicesCache
import com.github.damontecres.wholphin.services.hilt.IoDispatcher
import com.github.damontecres.wholphin.services.tvprovider.LauncherRows
import com.github.damontecres.wholphin.ui.toServerString
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import org.jellyfin.sdk.Jellyfin
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.quickConnectApi
import org.jellyfin.sdk.api.client.extensions.systemApi
import org.jellyfin.sdk.api.client.extensions.userApi
import org.jellyfin.sdk.model.api.AuthenticationResult
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import timber.log.Timber
import java.time.ZonedDateTime
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds

/**
 * Handles managing the current server & user as well as adding & removing new ones
 */
@Singleton
class ServerRepository
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        val jellyfin: Jellyfin,
        val serverDao: JellyfinServerDao,
        val apiClient: ApiClient,
        val userPreferencesDataStore: DataStore<AppPreferences>,
        @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
        private val kidProtectionStore: KidProtectionStore,
    ) {
        /**
         * The session coordinator's lock (plan 4.1, 4.2). Every change of the shared [ApiClient]'s credentials,
         * [current] and [currentUserDto] holds it, and lands in one non-suspending [commitSession] step, so a session
         * change never interleaves with another one. Network calls stay outside it.
         */
        private val sessionMutex = Mutex()
        private val backgroundScope = CoroutineScope(SupervisorJob() + ioDispatcher)

        @Volatile
        private var publicInfoRefreshJob: Job? = null

        private var _current = MutableStateFlow<CurrentUser?>(null)
        val current: StateFlow<CurrentUser?> = _current

        private val _sessionEpoch = MutableStateFlow(0L)

        /**
         * Kid content rules (contract section 10, review round 2): goes up every time the session or its ceiling changes,
         * in the same commit step, right after [current] changes. A decision taken under one epoch (a filtered response,
         * a playback permit, a saved list) is only used while it is still the epoch. Read it before [current].
         */
        val sessionEpoch: StateFlow<Long> = _sessionEpoch

        private fun nextEpoch() {
            _sessionEpoch.update { it + 1 }
        }

        /** The session the last [assignSession] published; a policy refresh of it doesn't replace it */
        private var publishedSession: CurrentUser? = null

        /**
         * Kid profiles: the last session a switch published, with the session ceiling from before that switch
         * (review round 5) and whether it was entered yet (review round 6). Only a newer publication or a withdrawal
         * replaces it, so a withdrawal still finds it after the chooser teardown ended that session. Changed under
         * [sessionMutex], and only read or changed on the main thread ([commitSession] steps and [markEntered]).
         */
        private var lastPublication: Publication? = null

        private var _currentUserDto = MutableStateFlow<UserDto?>(null)
        val currentUserDto: UserDto? get() = _currentUserDto.value
        val currentUserDtoFlow: StateFlow<UserDto?> get() = _currentUserDto

        val currentServer: JellyfinServer? get() = _current.value?.server
        val currentServerFlow: Flow<JellyfinServer?> get() = _current.map { it?.server }
        val currentUser: JellyfinUser? get() = _current.value?.user

        @OptIn(ExperimentalCoroutinesApi::class)
        val currentUserFlow: Flow<JellyfinUser?>
            get() =
                _current
                    .flatMapLatest { user ->
                        if (user?.user != null) {
                            serverDao
                                .getUserFlow(user.user.serverId, user.user.id)
                                .onStart { emit(user.user) }
                                .distinctUntilChanged()
                        } else {
                            flowOf(null)
                        }
                    }

        /** The current user as saved now; [current] keeps the settings the session started with */
        suspend fun getSavedCurrentUser(): JellyfinUser? =
            currentUser?.let { user -> withContext(ioDispatcher) { serverDao.getUser(user.serverId, user.id) } ?: user }

        internal suspend fun isDeviceProtected(): Boolean = BuildConfig.KID_PROFILES_ENABLED && kidProtectionStore.isProtected()

        /**
         * Adds a server to the app database and updated the [ApiClient] to the server's URL
         *
         * The current user is removed
         */
        suspend fun addAndChangeServer(server: JellyfinServer) {
            withContext(ioDispatcher) {
                serverDao.addOrUpdateServer(server)
            }
            sessionMutex.withLock {
                commitSession { assignSession(null, null, baseUrl = server.url) }
            }
        }

        /**
         * The one step that changes the session (plan 4.1, 4.2); the caller holds [sessionMutex]. [step] runs on the
         * main thread without suspending, so it sees the session as it is right then: it revalidates whatever it
         * depends on there, and the shared client's token, [currentUserDto] and [current] change together.
         */
        private suspend fun <T> commitSession(step: () -> T): T = withContext(WholphinDispatchers.Main) { step() }

        /**
         * Sets the shared client's credentials and the session together; only called inside a [commitSession] step.
         * WeaselFin: the user's policy goes out first, so anything that reacts to the new user (the Seerr kid guard)
         * already sees that user's policy.
         */
        private fun assignSession(
            current: CurrentUser?,
            userDto: UserDto?,
            baseUrl: String? = current?.server?.url ?: apiClient.baseUrl,
        ) {
            apiClient.update(baseUrl = baseUrl, accessToken = current?.user?.accessToken)
            _currentUserDto.value = userDto
            _current.value = current
            nextEpoch()
            publishedSession = current
        }

        /**
         * Saves the server & User to the app database and updates the [ApiClient] to use this server & user
         *
         * The user is fetched with a client scoped to this call, so the shared [ApiClient] and [current] only
         * change once the switch completes. [beforePublish] sees the user with its freshly fetched server policy
         * and may throw (eg [com.github.damontecres.wholphin.kids.ProfileGateException]) to abort the switch;
         * the refreshed policy columns of an already saved profile are still recorded. [beforePublish] runs under the
         * session lock that serializes every switch, so its gate check holds until the switch is published.
         * [authorize] runs in the very step that publishes, after the switch was persisted, and may throw to refuse it
         * (eg an unlock that expired meanwhile, or a chooser flow the user left): nothing is published and the
         * journalled switch is aborted. It is given the session about to be published, the one this returns.
         *
         * Kid profiles (review round 6): with an [entryOwner], the session is published but not entered until that
         * owner calls [markEntered] where it navigates into it. Until then, the next switch (or gate evaluation) that
         * isn't [entryOwner]'s withdraws it first; see [withdrawUnentered]. Its switch stays journalled until then too
         * (review round 7): the session ceiling reads unknown until [finishEntry] records the entry, so a process death
         * before that restarts gated, never at the published profile's ceiling.
         *
         * Kid profiles (review round 9): every switch needs its [authorize] check; without one it is refused before any
         * request (see [requireAuthorized]). A change to the current session's own settings is not a switch: see
         * [updateCurrentUserLanguage].
         *
         * Kid profiles (review round 10): [user] may be a copy from before a PIN or login requirement was saved; the
         * profile is saved and published with the ones saved by the time it is persisted (see [withSavedColumns]).
         *
         * Kid profiles (review round 11): if the fetched user has no policy, the switch is gated, saved and published
         * with the restriction saved by the time it holds the session lock, never [user]'s older one (see
         * [withSavedPolicy]). [user]'s local preferences are never saved over newer ones either.
         */
        suspend fun changeUser(
            server: JellyfinServer,
            user: JellyfinUser,
            beforePublish: (suspend (JellyfinUser) -> Unit)? = null,
            authorize: ((CurrentUser) -> Unit)? = null,
            entryOwner: Any? = null,
        ): CurrentUser = switchUser(server, user, beforePublish, authorize, entryOwner, newPin = null, newDisplayName = null)

        /**
         * [changeUser]; [newPin] and [newDisplayName] are a PIN and name set in this switch's own sign-in flow, saved
         * over any saved meanwhile
         */
        private suspend fun switchUser(
            server: JellyfinServer,
            user: JellyfinUser,
            beforePublish: (suspend (JellyfinUser) -> Unit)?,
            authorize: ((CurrentUser) -> Unit)?,
            entryOwner: Any?,
            newPin: String?,
            newDisplayName: String?,
        ): CurrentUser =
            withContext(ioDispatcher) {
                requireAuthorized(authorize)
                if (server.id != user.serverId) {
                    throw IllegalStateException("User is not part of the server")
                }
                Timber.v("Changing user to ${user.name} on ${server.url}")
                val trace = PerfTrace.token()
                PerfTrace.stage("profile_api_start", trace)
                // Same client & device identity as the shared client, so the server sees one device
                val scopedApi =
                    jellyfin.createApi(
                        server.url,
                        user.accessToken,
                        apiClient.clientInfo,
                        apiClient.deviceInfo,
                        apiClient.httpClientOptions,
                    )
                // Only the public server name/version can be reused. The profile and its access policy are always live.
                com.github.damontecres.wholphin.WholphinApplication
                    .awaitMediaPreconnect(server.url)
                PerfTrace.stage("profile_start", trace)
                val savedServer = getServerSharedPreferences(context)
                var verifiedAt: Long? = null
                val reusableServerInfo = canReuseServerInfo(server, savedServer, System.currentTimeMillis())
                // For an already-known compatible server, run GET /Users/Me solo on the warm preconnected
                // socket so getPublicSystemInfo() never contends with auth; refresh server metadata after publish.
                val deferServerInfo = !reusableServerInfo && hasCompatibleServerVersion(server)
                val (userDto, updatedServer) =
                    if (reusableServerInfo || deferServerInfo) {
                        PerfTrace.stage(if (reusableServerInfo) "public_info_recent" else "public_info_deferred", trace)
                        val userDto by scopedApi.userApi.getCurrentUser()
                        PerfTrace.stage("profile_received", trace)
                        userDto to server
                    } else {
                        coroutineScope {
                            val serverInfo =
                                async {
                                    try {
                                        PerfTrace.stage("public_info_start", trace)
                                        val sysInfo by scopedApi.systemApi.getPublicSystemInfo()
                                        PerfTrace.stage("public_info_ready", trace)
                                        if (sysInfo.id?.toUUIDOrNull() == server.id) verifiedAt = System.currentTimeMillis()
                                        server.copy(name = sysInfo.serverName, version = sysInfo.version)
                                    } catch (ex: CancellationException) {
                                        throw ex
                                    } catch (ex: Exception) {
                                        Timber.w(ex, "Exception fetching public system info")
                                        server
                                    }
                                }
                            val userDto by scopedApi.userApi.getCurrentUser()
                            PerfTrace.stage("profile_received", trace)
                            userDto to serverInfo.await()
                        }
                    }
                val fetchedUser =
                    user
                        .copy(
                            id = userDto.id,
                            name = userDto.name,
                        ).withPolicyOf(userDto)
                // One session mutation at a time (plan 4.1, 4.2): the fresh gate check, the journal, publication and
                // completion of a switch never interleave with another switch, so a session can't end up with the
                // ceiling of the profile switched to just before or after it
                val currentUser =
                    sessionMutex.withLock {
                        // Kid profiles (review round 6): never gated or published against the ceiling of a session
                        // a left flow published but never entered
                        withdrawUnenteredLocked(entryOwner)
                        // Review round 11: without a fetched policy, gated, saved and published with the saved one
                        val updatedUser = if (userDto.policy == null) withSavedPolicy(fetchedUser) else fetchedUser
                        if (beforePublish != null) {
                            try {
                                beforePublish.invoke(updatedUser)
                            } catch (ex: Exception) {
                                if (updatedUser.rowId > 0) {
                                    if (BuildConfig.KID_PROFILES_ENABLED && updatedUser.profileKind != ProfileKind.ADULT) {
                                        // Never a kid row on an unprotected device
                                        kidProtectionStore.protect()
                                    }
                                    serverDao.updateUserPolicy(
                                        updatedUser.rowId,
                                        updatedUser.maxParentalRating,
                                        updatedUser.policyState,
                                    )
                                }
                                throw ex
                            }
                        }
                        val serverRowUnchanged =
                            updatedUser.rowId > 0 &&
                                savedServer.getString(INFO_SERVER, null) == updatedServer.id.toString() &&
                                savedServer.getString(INFO_URL, null) == updatedServer.url &&
                                savedServer.getString(INFO_NAME, null) == updatedServer.name &&
                                savedServer.getString(INFO_VERSION, null) == updatedServer.version
                        publishSwitch(
                            updatedServer,
                            updatedUser,
                            userDto,
                            authorize,
                            entryOwner,
                            newPin,
                            newDisplayName,
                            serverRowUnchanged = serverRowUnchanged,
                        ).also {
                            if (verifiedAt != null ||
                                savedServer.getString(SERVER_URL_KEY, null) != updatedServer.url ||
                                savedServer.getString(ACCESS_TOKEN_KEY, null) != it.user.accessToken ||
                                savedServer.getString(INFO_NAME, null) != updatedServer.name
                            ) {
                                savedServer.edit {
                                    putString(SERVER_URL_KEY, updatedServer.url)
                                    putString(ACCESS_TOKEN_KEY, it.user.accessToken)
                                    putString(INFO_NAME, updatedServer.name)
                                    verifiedAt?.let { at ->
                                        putString(INFO_SERVER, server.id.toString())
                                        putString(INFO_URL, server.url)
                                        putString(INFO_VERSION, updatedServer.version)
                                        putLong(INFO_CHECKED_AT, at)
                                    }
                                }
                            }
                        }
                    }
                PerfTrace.stage("profile_verified", trace)
                if (deferServerInfo) {
                    schedulePublicInfoRefresh(scopedApi, updatedServer, savedServer)
                }
                return@withContext currentUser
            }

        private fun schedulePublicInfoRefresh(
            scopedApi: ApiClient,
            server: JellyfinServer,
            savedServer: SharedPreferences,
        ) {
            publicInfoRefreshJob?.cancel()
            publicInfoRefreshJob =
                backgroundScope.launch {
                    try {
                        delay(PUBLIC_INFO_REFRESH_DELAY_MS)
                        val active = _current.value?.server
                        if (active == null || active.id != server.id || active.url != server.url) return@launch
                        val sysInfo by scopedApi.systemApi.getPublicSystemInfo()
                        if (sysInfo.id?.toUUIDOrNull() != server.id) return@launch
                        val now = System.currentTimeMillis()
                        val refreshed = server.copy(name = sysInfo.serverName, version = sysInfo.version)
                        savedServer.edit {
                            putString(INFO_SERVER, server.id.toString())
                            putString(INFO_URL, server.url)
                            putString(INFO_NAME, refreshed.name)
                            putString(INFO_VERSION, refreshed.version)
                            putLong(INFO_CHECKED_AT, now)
                        }
                        if (refreshed != server) {
                            sessionMutex.withLock {
                                val currentNow = _current.value
                                if (currentNow?.server?.id == refreshed.id && currentNow.server.url == refreshed.url) {
                                    serverDao.addOrUpdateServer(refreshed)
                                    commitSession {
                                        _current.update {
                                            if (it?.server?.id == refreshed.id && it.server.url == refreshed.url) {
                                                it.copy(server = refreshed)
                                            } else {
                                                it
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.w(ex, "Background public system info refresh failed")
                    }
                }
        }

        /**
         * Kid profiles (review round 9): only a switch that passed the gate publishes a profile, so each one brings the
         * check that runs in its publishing step ([KidSessionGateImpl.switchTo], [KidSessionGateImpl.signInKid], a
         * chooser flow's fresh sign-in). A caller without one would publish ungated over whatever session is current by
         * then, so it fails closed: nothing is fetched, journalled or published. Upstream builds don't gate.
         */
        private fun requireAuthorized(authorize: ((CurrentUser) -> Unit)?) {
            check(!BuildConfig.KID_PROFILES_ENABLED || authorize != null) {
                "A kid-profiles switch must go through the gate and be authorized when it is published"
            }
        }

        /**
         * Saves and publishes a switch that passed the gate; the caller holds [sessionMutex]. Kid profiles: the
         * switch is journalled first, and whether it ends completed (destination's ceiling) or aborted (previous
         * ceiling) depends only on whether [current] was actually published, never on how the dispatcher returned:
         * a cancellation that lands after publication still completes it (plan 4.2). [authorize] is checked in the
         * publishing step itself; if it throws, nothing is published and the switch is aborted.
         *
         * Review round 7: a session published for an [entryOwner] doesn't complete its switch yet. The journal is held
         * open ([KidProtectionStore.holdSwitch]) until [finishEntry] records the entry or a withdrawal closes it.
         *
         * Review round 10: [user] is saved with the auth columns saved by now ([withSavedColumns]); only [newPin] wins.
         * Review round 11: its local preferences too; only [newDisplayName] wins. Its policy columns are [user]'s, the
         * ones the gate checked.
         */
        private suspend fun publishSwitch(
            server: JellyfinServer,
            user: JellyfinUser,
            userDto: UserDto,
            authorize: ((CurrentUser) -> Unit)?,
            entryOwner: Any?,
            newPin: String?,
            newDisplayName: String?,
            serverRowUnchanged: Boolean = false,
        ): CurrentUser {
            // Kid profiles: protection is on before a kid row is admitted, and the switch is journalled so an
            // interruption before it completes restarts gated (unknown ceiling), never at a higher one.
            // Steady-state cold start of an unprotected adult whose stored ceiling is already Unlimited needs no
            // journal DataStore fsyncs.
            val needsJournal =
                BuildConfig.KID_PROFILES_ENABLED &&
                    (
                        user.profileKind != ProfileKind.ADULT ||
                            entryOwner != null ||
                            kidProtectionStore.isProtected() ||
                            kidProtectionStore.sessionCeiling() != ProfileCeiling.Unlimited
                    )
            val journalled =
                if (needsJournal) {
                    kidProtectionStore.beginSwitch(protect = user.profileKind != ProfileKind.ADULT)
                } else {
                    null
                }
            val switchId = journalled?.id
            // Kid profiles: what a withdrawal of this session restores (review round 5), the effective ceiling the
            // journal recorded (review round 8)
            val ceilingBefore = journalled?.ceilingBefore
            var published: CurrentUser? = null
            try {
                // Review round 5: inside the journal's settlement, so a cancellation while it waits aborts the switch
                if (journalled != null && user.profileKind != ProfileKind.ADULT) clearLauncherBeforeKidSession()
                if (needsJournal || !serverRowUnchanged) {
                    serverDao.addOrUpdateServer(server)
                }
                // Read and written with no suspension in between, under the lock every auth and local preference change
                // holds. Skip the SQLite write only on a steady-state unprotected adult start when every column matches.
                val (userToSave, userRowUnchanged) = mergeWithSavedColumns(user, newPin, newDisplayName)
                val savedUser = if (!needsJournal && userRowUnchanged) userToSave else serverDao.addOrUpdateUser(userToSave)
                val targetServerId = server.id.toServerString()
                val targetUserId = savedUser.id.toServerString()
                userPreferencesDataStore.updateData {
                    if (it.currentServerId == targetServerId && it.currentUserId == targetUserId) {
                        it
                    } else {
                        it
                            .toBuilder()
                            .apply {
                                currentServerId = targetServerId
                                currentUserId = targetUserId
                            }.build()
                    }
                }
                val currentUser = CurrentUser(server, savedUser)
                commitSession {
                    // No suspension between this last authorization check and publication (plan 4.1, 4.3)
                    authorize?.invoke(currentUser)
                    // [published] records that the session changed even if a cancellation is delivered on the way back
                    assignSession(currentUser, userDto)
                    published = currentUser
                    if (ceilingBefore != null) {
                        lastPublication = Publication(currentUser, ceilingBefore, entryOwner, switchId.takeIf { entryOwner != null })
                    }
                }
            } catch (ex: Throwable) {
                if (switchId != null) {
                    withContext(NonCancellable) {
                        val publishedUser = published
                        if (publishedUser != null) {
                            // Published, then interrupted: the session is the destination's, so is its ceiling
                            settlePublished(switchId, publishedUser, entryOwner)
                        } else {
                            // Nothing was published: the previous session ceiling still applies
                            kidProtectionStore.abortSwitch(switchId)
                        }
                    }
                }
                throw ex
            }
            val currentUser = published!!
            if (switchId != null) {
                withContext(NonCancellable) { settlePublished(switchId, currentUser, entryOwner) }
            }
            return currentUser
        }

        /**
         * Kid content rules (review rounds 3 and 4): a protected TV shows no launcher rows. Protection is persisted by
         * now; the rows are cleared (under the launcher lock, off the main thread) before the kid session is published,
         * waiting at most [LAUNCHER_CLEAR_WAIT]. If that fails or takes longer, the kid session is still published and
         * another clear is queued: the TV's home screen is outside the app's gate, so it never blocks a kid sign-in.
         */
        private suspend fun clearLauncherBeforeKidSession() {
            val cleared = withTimeoutOrNull(LAUNCHER_CLEAR_WAIT) { LauncherRows.clearAsync(context, ioDispatcher).await() }
            if (cleared != true) {
                Timber.w("Launcher rows not cleared before a kid session (%s), retrying", if (cleared == null) "timed out" else "failed")
                LauncherRows.requestClear(context)
            }
        }

        /**
         * Kid profiles (review round 10): [user], a copy taken before the switch's network work, with the PIN and login
         * requirement its saved row has now, so the switch never reverts an auth change saved meanwhile. Only a PIN
         * the switch's own sign-in flow set ([newPin], the deferred in-flow PIN setup) replaces the saved one.
         *
         * Review round 11: the same for its local preferences (app preferences, UI language and shown name): only a
         * name its own sign-in flow set ([newDisplayName]) replaces the saved one. The caller holds [sessionMutex],
         * which every change of these columns holds too, and writes the result right away.
         */
        private fun mergeWithSavedColumns(
            user: JellyfinUser,
            newPin: String?,
            newDisplayName: String?,
        ): Pair<JellyfinUser, Boolean> {
            if (!BuildConfig.KID_PROFILES_ENABLED) return user to false
            val saved = savedRowOf(user) ?: return user to false
            val merged =
                user.copy(
                    pin = newPin ?: saved.pin,
                    requireLogin = saved.requireLogin,
                    uiLanguage = saved.uiLanguage,
                    appPreferences = saved.appPreferences,
                    displayName = newDisplayName ?: saved.displayName,
                )
            return merged to (merged.rowId > 0 && merged == saved)
        }

        /**
         * Kid profiles (review round 11): [user], whose fetched server user had no policy, with the restriction its
         * saved row has now (plan 4.1: the cached restriction is kept when it can't be refreshed), never the older one
         * [user] was copied with. Without a saved row it is unknown (fail closed). The caller holds [sessionMutex],
         * which every policy write holds too, so the gate checks and the switch saves and publishes this same row.
         */
        private fun withSavedPolicy(user: JellyfinUser): JellyfinUser {
            if (!BuildConfig.KID_PROFILES_ENABLED) return user
            val saved = savedRowOf(user)
            return user.copy(
                maxParentalRating = saved?.maxParentalRating,
                policyState = saved?.policyState ?: PolicyState.UNKNOWN,
            )
        }

        /** [user]'s saved row, if it is still the one [user] was copied from */
        private fun savedRowOf(user: JellyfinUser): JellyfinUser? =
            serverDao.getUser(user.serverId, user.id)?.takeIf { user.rowId <= 0 || it.rowId == user.rowId }

        /**
         * Kid profiles: the switch [switchId] published [published]. Without an [entryOwner] it completes, and the
         * session ceiling is the destination's from now on (plan 4.2). With one, the journal stays open until that
         * owner enters it (review round 7), recording what entering or withdrawing it applies.
         */
        private suspend fun settlePublished(
            switchId: String,
            published: CurrentUser,
            entryOwner: Any?,
        ) {
            if (entryOwner == null) {
                kidProtectionStore.completeSwitch(switchId, published.user.profileCeiling)
            } else {
                kidProtectionStore.holdSwitch(switchId, published.user.profileCeiling)
            }
        }

        /**
         * Restores a session for the given server & user such as when the app reopens
         *
         * If user has a PIN, this returns false
         */
        suspend fun restoreSession(
            serverId: UUID?,
            userId: UUID?,
        ): CurrentUser? {
            if (serverId == null || userId == null) {
                sessionMutex.withLock { commitSession { assignSession(null, null) } }
                return null
            }
            val serverAndUsers =
                withContext(ioDispatcher) {
                    serverDao.getServer(serverId)
                } ?: return null
            if (_current.value.isIdentity(serverId, userId)) {
                restoreCurrentSession(serverId, userId)?.let { return it }
            }
            // Kid profiles: never an ungated switch (another session was published meanwhile, or it is another profile);
            // the restore paths go through KidSessionGateImpl.restoreGated (review round 9)
            if (BuildConfig.KID_PROFILES_ENABLED) return null
            val user = serverAndUsers.users.firstOrNull { it.id == userId } ?: return null
            return changeUser(serverAndUsers.server, user)
        }

        /**
         * The restore shortcut: re-applies the current session's credentials to the shared [ApiClient] if
         * [serverId]/[userId] is still the current session once the session lock is held, then (kid profiles)
         * refreshes its policy outside the lock.
         *
         * @return the session, or null (nothing changed) if another session was published meanwhile
         */
        suspend fun restoreCurrentSession(
            serverId: UUID,
            userId: UUID,
        ): CurrentUser? {
            sessionMutex.withLock {
                // Kid profiles (review round 6): a session nobody entered is withdrawn, never restored
                withdrawUnenteredLocked(null)
                commitSession {
                    _current.value?.takeIf { it.isIdentity(serverId, userId) }?.also {
                        Timber.v("Restoring session for current user, so shortcut")
                        apiClient.update(baseUrl = it.server.url, accessToken = it.user.accessToken)
                    }
                }
            } ?: return null
            if (BuildConfig.KID_PROFILES_ENABLED) {
                try {
                    updateUserDto()
                } catch (ex: Exception) {
                    // Keep the cached policy columns
                    Timber.w(ex, "Could not refresh the current user's policy")
                }
            }
            return _current.value?.takeIf { it.isIdentity(serverId, userId) }
        }

        suspend fun fetchLastUsedServer(serverId: UUID?): JellyfinServer? =
            withContext(ioDispatcher) {
                serverId?.let { serverDao.getServer(serverId)?.server }
            }

        /**
         * Kid profiles chooser teardown (plan 4.1): ends the in-memory session so account-bound work keyed on
         * [current] is cancelled and the shared [ApiClient] holds no token while the profile screen shows.
         * The saved current profile is cleared too (like [switchServerOrUser]); saved profiles, protection and the
         * session ceiling are untouched. A session published after this was called is left alone.
         */
        suspend fun endSessionForChooser() {
            val ending = _current.value
            sessionMutex.withLock {
                val ended =
                    commitSession {
                        _current.value.isSameIdentity(ending).also { if (it) assignSession(null, null) }
                    }
                if (ended) clearSavedSession(clearServer = true)
            }
        }

        /**
         * Kid profiles: withdraws [published], a session a chooser flow published but that flow was left before it
         * navigated into it (review round 4). Ends it like [endSessionForChooser], but only while [published] is still
         * the session that was published last; any later session is left alone. The session ceiling its switch set
         * goes too (review round 5): back to the one from before that switch, never higher (plan 4.1, 4.2), even if the
         * chooser teardown already ended the session.
         */
        suspend fun endSessionForChooser(published: CurrentUser) {
            sessionMutex.withLock {
                withContext(NonCancellable) {
                    val publication =
                        commitSession {
                            lastPublication?.takeIf { it.session === published }?.also { lastPublication = null }
                        }
                    withdrawLocked(published, publication)
                }
            }
        }

        /**
         * Kid profiles (review round 6): withdraws the last published session if it is still waiting to be entered
         * by an owner other than [owner] (a chooser flow left before it navigated into it), like
         * [endSessionForChooser]: its session ends and the session ceiling goes back to the one from before its
         * switch. Called before a gate evaluation, so nothing is ever evaluated against that session's ceiling.
         */
        suspend fun withdrawUnentered(owner: Any? = null) {
            if (!BuildConfig.KID_PROFILES_ENABLED) return
            sessionMutex.withLock { withdrawUnenteredLocked(owner) }
        }

        /** [withdrawUnentered]; the caller holds [sessionMutex] */
        private suspend fun withdrawUnenteredLocked(owner: Any?) {
            if (!BuildConfig.KID_PROFILES_ENABLED) return
            // Under sessionMutex, assignSession advances the epoch before any lastPublication is installed.
            // A later chooser teardown can clear current while leaving that publication to be withdrawn.
            if (PerfFeatures.home && _sessionEpoch.value == 0L) return
            // An entry its owner hasn't recorded yet is recorded first (review round 7)
            finishEntryLocked()
            // Taken off [lastPublication] in one main-thread step, so it can't be entered any more, and then
            // withdrawn even if the caller is cancelled meanwhile
            withContext(NonCancellable) {
                val publication =
                    commitSession {
                        lastPublication?.takeIf { !it.entered && it.owner !== owner }?.also { lastPublication = null }
                    } ?: return@withContext
                Timber.i("Withdrawing a published session nobody entered before the next switch")
                withdrawLocked(publication.session, publication)
            }
        }

        /**
         * Withdraws [published]: [publication]'s ceiling from before its switch first (never raising the stored one),
         * so no later switch is gated against the withdrawn session's ceiling, then the session itself if it is still
         * the one published last. The caller holds [sessionMutex] and has taken [publication] off [lastPublication].
         */
        private suspend fun withdrawLocked(
            published: CurrentUser,
            publication: Publication?,
        ) {
            // Review round 7: its switch's journal, if still held open, closes by its id
            if (publication != null) kidProtectionStore.withdrawSwitch(publication.ceilingBefore, publication.heldSwitchId)
            val ended =
                commitSession {
                    (publishedSession === published && _current.value != null).also { if (it) assignSession(null, null) }
                }
            if (ended) clearSavedSession(clearServer = true)
        }

        /**
         * Kid profiles (review round 6): [owner] enters [published], the session its switch published with that
         * [owner]. Called on the main thread, in the very step that navigates into it.
         *
         * @return whether it may navigate: false if [published] was withdrawn or replaced meanwhile
         */
        fun markEntered(
            owner: Any,
            published: CurrentUser,
        ): Boolean {
            if (!BuildConfig.KID_PROFILES_ENABLED) return true
            val publication = lastPublication?.takeIf { it.session === published && it.owner === owner } ?: return false
            publication.entered = true
            return true
        }

        /**
         * Kid profiles (review round 7): records durably that the session [markEntered] marked entered was entered,
         * closing its switch's journal with the published profile's ceiling. Until then the session ceiling reads
         * unknown (gated). The owner calls this right after the step that navigated, even if it is cancelled; the next
         * withdrawal check ([withdrawUnentered], before every switch and gate evaluation) records it too, so an entered
         * session never stays journalled while the app runs.
         */
        suspend fun finishEntry() {
            if (!BuildConfig.KID_PROFILES_ENABLED) return
            sessionMutex.withLock { finishEntryLocked() }
        }

        /**
         * [finishEntry]; the caller holds [sessionMutex]. Review round 8: the publication keeps its switch until the
         * entry is written, so if that write fails the session stays gated (unknown) and the next call retries it.
         */
        private suspend fun finishEntryLocked() {
            withContext(NonCancellable) {
                val (publication, switchId) =
                    commitSession {
                        lastPublication?.takeIf { it.entered }?.let { publication ->
                            publication.heldSwitchId?.let { publication to it }
                        }
                    } ?: return@withContext
                try {
                    kidProtectionStore.enterSwitch(switchId)
                } catch (ex: Exception) {
                    Timber.w(ex, "Could not record the entered session; it stays gated until this is retried")
                    return@withContext
                }
                commitSession { if (publication.heldSwitchId == switchId) publication.heldSwitchId = null }
            }
        }

        /** Clears the saved current profile (and server); the caller holds [sessionMutex] */
        private suspend fun clearSavedSession(clearServer: Boolean) {
            userPreferencesDataStore.updateData {
                it
                    .toBuilder()
                    .apply {
                        if (clearServer) currentServerId = ""
                        currentUserId = ""
                    }.build()
            }
        }

        /**
         * Given a successful [AuthenticationResult], switch to the user that just authenticated
         */
        suspend fun changeUser(
            serverUrl: String,
            authenticationResult: AuthenticationResult,
            existingUser: JellyfinUser?,
            displayName: String? = null,
            newPin: String? = null,
            beforePublish: (suspend (JellyfinUser) -> Unit)? = null,
            authorize: ((CurrentUser) -> Unit)? = null,
            entryOwner: Any? = null,
        ) = withContext(ioDispatcher) {
            // Kid profiles: refused before anything is looked up (review round 9)
            requireAuthorized(authorize)
            val accessToken = authenticationResult.accessToken
            if (accessToken != null) {
                val authedUser = authenticationResult.user
                val server =
                    authenticationResult.serverId?.toUUIDOrNull()?.let {
                        JellyfinServer(
                            id = it,
                            name = authedUser?.serverName,
                            url = serverUrl,
                            null,
                        )
                    }
                if (server != null) {
                    val savedUser =
                        if (!BuildConfig.KID_PROFILES_ENABLED) {
                            existingUser
                        } else {
                            // Kid profiles: the selected profile is reused only if it is the one that just
                            // authenticated; anyone else gets their own saved row (keeping its PIN) or a new one
                            existingUser.ifSameIdentity(server.id, authedUser?.id)
                                ?: authedUser?.let { serverDao.getUser(server.id, it.id) }
                        }
                    val user =
                        authedUser?.let {
                            if (savedUser != null) {
                                Timber.d("Re-using existing user")
                                savedUser.copy(
                                    // Upstream: authenticating via the server always removes the PIN.
                                    // Kid profiles keep it, so re-auth can't strip a parent's protection.
                                    pin = newPin ?: if (BuildConfig.KID_PROFILES_ENABLED) savedUser.pin else null,
                                    accessToken = accessToken,
                                    lastUsed = ZonedDateTime.now(),
                                    displayName = displayName ?: savedUser.displayName,
                                )
                            } else {
                                Timber.d("Creating new user")
                                JellyfinUser(
                                    id = it.id,
                                    name = it.name,
                                    serverId = server.id,
                                    accessToken = accessToken,
                                    pin = newPin,
                                    lastUsed = ZonedDateTime.now(),
                                    displayName = displayName,
                                )
                            }
                        }
                    if (user != null) {
                        return@withContext switchUser(server, user, beforePublish, authorize, entryOwner, newPin, displayName)
                    } else {
                        throw IllegalArgumentException("Authentication result's user was null")
                    }
                } else {
                    throw IllegalArgumentException("Authentication result's serverId not valid: ${authenticationResult.serverId}")
                }
            } else {
                throw IllegalArgumentException("Authentication result's access token was null")
            }
        }

        /** The saved Homes of a profile removed from this TV, the kid's and the adult's */
        private fun purgeSavedHomes(
            serverId: UUID,
            userId: UUID,
        ) {
            KidHomeCache.purgeUser(context, serverId, userId)
            SavedHome.purgeUser(context, serverId, userId)
            SavedCollections.purgeUser(context, serverId, userId)
            SavedLibraryRows.purgeUser(context, serverId, userId)
            StreamingServicesCache.purgeUser(context, serverId, userId)
        }

        /**
         * Removes [user] from this TV, ending the session if it is theirs. [authorize] runs first in the coordinator's
         * main-thread step and may throw to refuse the removal (kid profiles: the chooser flow that asked was left).
         */
        suspend fun removeUser(
            user: JellyfinUser,
            authorize: (() -> Unit)? = null,
        ) {
            sessionMutex.withLock {
                // Ends the session only if it still is this user's
                val ended =
                    commitSession {
                        authorize?.invoke()
                        (_current.value?.user?.id == user.id).also { if (it) assignSession(null, null) }
                    }
                if (ended) clearSavedSession(clearServer = false)
            }
            // Signed in here again, they choose about a PIN again. First, so leaving in between never keeps the choice
            if (BuildConfig.KID_PROFILES_ENABLED) kidProtectionStore.setNoPin(user.serverId, user.id, false)
            withContext(ioDispatcher) {
                serverDao.deleteUser(user.serverId, user.id)
                purgeSavedHomes(user.serverId, user.id)
            }
        }

        /**
         * Contract 12.5 (review round 1): removes [kid], a saved kid whose token the server answered with 401, only if its
         * saved row is still that kid with that same token and it isn't the current session's profile. The session check
         * and the conditional delete are one critical section under [sessionMutex], so no switch can publish it in between,
         * and a row signed in again meanwhile (a new token) is kept. Returns whether it was removed.
         */
        suspend fun removeSignedOutKid(kid: JellyfinUser): Boolean {
            val token = kid.accessToken ?: return false
            if (kid.rowId <= 0) return false
            return sessionMutex.withLock {
                val inUse = commitSession { _current.value.isIdentity(kid.serverId, kid.id) }
                if (inUse) return@withLock false
                withContext(ioDispatcher) {
                    (serverDao.deleteKidWithToken(kid.rowId, token) > 0).also { removed ->
                        if (removed) purgeSavedHomes(kid.serverId, kid.id)
                    }
                }
            }
        }

        /**
         * A removal that needs no PIN (contract 12.4, v1.7, review): removes [user] only while its saved row still has no
         * PIN (a PIN cached meanwhile, eg by the chooser's account sync, keeps it) and, with [adultOnly], is still an adult,
         * and only if it isn't the current session's profile. [authorize] runs first in the main-thread step and may throw
         * to refuse (the chooser flow that asked was left). The checks and the conditional delete are one critical section
         * under [sessionMutex]. Returns whether it was removed.
         */
        suspend fun removePinlessUser(
            user: JellyfinUser,
            adultOnly: Boolean,
            authorize: (() -> Unit)? = null,
        ): Boolean {
            if (user.rowId <= 0) return false
            return sessionMutex.withLock {
                val inUse =
                    commitSession {
                        authorize?.invoke()
                        _current.value.isIdentity(user.serverId, user.id)
                    }
                if (inUse) return@withLock false
                val policyState = if (adultOnly) PolicyState.ADULT.dbValue else null
                // Its choice about a PIN goes with it, also when whoever asked leaves in between
                withContext(ioDispatcher + NonCancellable) {
                    (serverDao.deletePinlessUser(user.rowId, policyState) > 0).also { removed ->
                        if (removed) {
                            kidProtectionStore.setNoPin(user.serverId, user.id, false)
                            purgeSavedHomes(user.serverId, user.id)
                        }
                    }
                }
            }
        }

        /**
         * Whether [accessToken] belongs to this TV now: the current session's, or saved in a profile's row (review round 2).
         * A switch that failed may have saved or published its sign-in before failing (eg its journal write after
         * publication); such a token must never be signed out by whoever started the switch.
         */
        suspend fun isTokenInUse(accessToken: String): Boolean =
            sessionMutex.withLock {
                _current.value?.user?.accessToken == accessToken ||
                    withContext(ioDispatcher) { serverDao.getUserByAccessToken(accessToken) } != null
            }

        suspend fun removeServer(server: JellyfinServer) {
            sessionMutex.withLock {
                val ended =
                    commitSession {
                        (_current.value?.server?.id == server.id).also { if (it) assignSession(null, null, baseUrl = null) }
                    }
                if (ended) clearSavedSession(clearServer = true)
            }
            if (BuildConfig.KID_PROFILES_ENABLED) kidProtectionStore.forgetNoPin(server.id)
            withContext(ioDispatcher) {
                serverDao.deleteServer(server.id)
                KidHomeCache.purgeServer(context, server.id)
                SavedHome.purgeServer(context, server.id)
                SavedCollections.purgeServer(context, server.id)
                SavedLibraryRows.purgeServer(context, server.id)
                StreamingServicesCache.purgeServer(context, server.id)
            }
        }

        suspend fun switchServerOrUser() {
            val leaving = _current.value
            sessionMutex.withLock {
                // A session published after this was called keeps its saved pointer
                if (_current.value.isSameIdentity(leaving)) clearSavedSession(clearServer = true)
            }
        }

        /**
         * Sets [user]'s PIN and login requirement. If [user] is the current session's profile, only those two change in
         * it (review round 9): [user] may be an older copy, so its policy, language and credentials never replace the
         * session's.
         *
         * Kid profiles (review round 10): one step under the session lock, so it never interleaves with another auth
         * change or with a switch saving this profile. On a protected device a PIN is never removed (plan 4.2): the
         * check of the PIN saved right then and the write are one Room statement, so a removal from a copy made before
         * a PIN was saved is refused. Only the PIN and login requirement of the saved row change. [allowPinRemoval]: the
         * grown-up accepted going without a PIN on a TV with kids (owner 2026-12-24), so the PIN may go.
         */
        suspend fun updateUserAuth(
            user: JellyfinUser,
            pin: String?,
            requireLogin: Boolean,
            allowPinRemoval: Boolean = false,
        ) {
            if (!BuildConfig.KID_PROFILES_ENABLED) {
                val updatedUser =
                    withContext(ioDispatcher) {
                        serverDao.addOrUpdateUser(user.copy(pin = pin, requireLogin = requireLogin))
                    }
                sessionMutex.withLock {
                    commitSession {
                        // Updating current user, so push out the change
                        _current.update { if (it.isIdentity(user.serverId, updatedUser.id)) it?.copy(user = updatedUser) else it }
                    }
                }
                return
            }
            sessionMutex.withLock {
                val keepPin = !allowPinRemoval && kidProtectionStore.isProtected()
                if (keepPin && pin.isNullOrBlank() && user.hasPin) throw PinRemovalBlocked()
                val written =
                    withContext(ioDispatcher) {
                        val rowId = user.rowId.takeIf { it > 0 } ?: serverDao.getUser(user.serverId, user.id)?.rowId
                        if (rowId == null) {
                            // Not saved yet, so there is no saved PIN or login requirement to keep
                            serverDao.addOrUpdateUser(user.copy(pin = pin, requireLogin = requireLogin))
                            true
                        } else if (serverDao.updateUserAuthUnlessPinRemoved(rowId, pin, requireLogin, allowPinRemoval = !keepPin) > 0) {
                            true
                        } else if (serverDao.getUserByRowId(rowId) != null) {
                            // Its row has a PIN by now, eg set after [user] was copied
                            throw PinRemovalBlocked()
                        } else {
                            // Removed from this TV meanwhile
                            false
                        }
                    }
                if (!written) return
                commitSession {
                    // Updating current user, so push out the change
                    _current.update {
                        when {
                            !it.isIdentity(user.serverId, user.id) -> it
                            else -> it?.copy(user = it.user.copy(pin = pin, requireLogin = requireLogin))
                        }
                    }
                }
            }
        }

        /**
         * Chooser "Remove PIN" (owner 2026-10-25), one step under the session lock, so no kid is admitted (nor a profile
         * made a kid) meanwhile (review round 1): with no kid row saved on this TV, [writeAccount] removes the account's
         * PIN; only once it did, the TV's leftover kid protection goes off and the saved row loses its PIN. With kids, or
         * when the account write fails, nothing changes on this TV.
         */
        suspend fun removePinWithoutKids(
            user: JellyfinUser,
            requireLogin: Boolean,
            writeAccount: suspend () -> Boolean,
        ): PinRemoval =
            sessionMutex.withLock {
                if (withContext(ioDispatcher) { serverDao.countKidUsers() } > 0) return@withLock PinRemoval.KIDS_ON_TV
                if (!writeAccount()) return@withLock PinRemoval.FAILED
                // The account has no PIN now: the TV follows, even if whoever asked has left
                withContext(NonCancellable) {
                    if (kidProtectionStore.isProtected() && !kidProtectionStore.clearProtection()) {
                        return@withContext PinRemoval.FAILED
                    }
                    withContext(ioDispatcher) {
                        val rowId = user.rowId.takeIf { it > 0 } ?: serverDao.getUser(user.serverId, user.id)?.rowId
                        if (rowId != null) serverDao.updateUserAuthUnlessPinRemoved(rowId, null, requireLogin, allowPinRemoval = true)
                    }
                    commitSession {
                        _current.update {
                            when {
                                !it.isIdentity(user.serverId, user.id) -> it
                                else -> it?.copy(user = it.user.copy(pin = null, requireLogin = requireLogin))
                            }
                        }
                    }
                    PinRemoval.REMOVED
                }
            }

        /**
         * Account PIN (contract 11.2): the saved PIN is a cache of the account's, and this replaces it with the PIN pulled
         * from the account (null clears it). Only the PIN column changes, under the session lock like every auth change;
         * if [user] is the current session's profile, only its PIN changes in the session too.
         *
         * Review round 1: whether the TV is kid-protected is read here, under the session lock (a kid sign-in turns
         * protection on under it), and a protected TV never clears a saved PIN: the guard is in the Room statement itself,
         * so a clear decided before protection came on removes nothing.
         *
         * @return whether the cache was written
         */
        suspend fun updateCachedPin(
            user: JellyfinUser,
            pin: String?,
        ): Boolean =
            sessionMutex.withLock {
                val allowPinRemoval = !(BuildConfig.KID_PROFILES_ENABLED && kidProtectionStore.isProtected())
                val written =
                    withContext(ioDispatcher) { serverDao.updateUserPin(user.serverId, user.id, pin, allowPinRemoval) } > 0
                if (!written) return@withLock false
                commitSession {
                    _current.update { if (it.isIdentity(user.serverId, user.id)) it?.copy(user = it.user.copy(pin = pin)) else it }
                }
                true
            }

        /**
         * Sets the UI language of [expected], the session it was chosen in: an update of that session, never a switch
         * (plan 4.1, review round 9). Under the session lock, it applies only while [expected] is still exactly the
         * current session and was entered; once another session was published, or this one ended or changed (eg a
         * refreshed policy), nothing is updated. It changes nothing but the profile's language: not the session's
         * credentials, the saved current profile, the kid-profile ceiling or the switch journal, and it publishes no
         * other profile. No request is made.
         *
         * @return the updated session, or null if [expected] isn't the current session any more
         */
        suspend fun updateCurrentUserLanguage(
            expected: CurrentUser,
            uiLanguage: String?,
        ): CurrentUser? =
            sessionMutex.withLock {
                if (!commitSession { isEnteredSession(expected) }) {
                    Timber.i("Not updating the language of a session that was replaced")
                    return@withLock null
                }
                // Only this column, so a PIN or policy saved meanwhile is kept
                withContext(ioDispatcher) { serverDao.updateUserLanguage(expected.user.rowId, uiLanguage) }
                commitSession {
                    // Nothing else changes the session while the lock is held; checked in the commit step anyway
                    if (isEnteredSession(expected)) {
                        expected.copy(user = expected.user.copy(uiLanguage = uiLanguage)).also { _current.value = it }
                    } else {
                        null
                    }
                }
            }

        /**
         * Applies [change] to only the app preferences of the saved profile [rowId] (review round 10), as saved by then:
         * [current] still has the ones from the start of its session. Kid profiles (review round 11): under the session
         * lock, so it never lands between a switch's read of that row and its write.
         */
        suspend fun updateUserAppPreferences(
            rowId: Int,
            change: (JellyfinUserPreferences) -> JellyfinUserPreferences,
        ) {
            sessionMutex.withLock {
                withContext(ioDispatcher) { serverDao.updateUserAppPreferences(rowId, change) }
            }
        }

        /** Whether [session] is exactly the current session and no publication awaits its entry; on the main thread */
        private fun isEnteredSession(session: CurrentUser): Boolean =
            _current.value === session && session.user.rowId > 0 && lastPublication?.entered != false

        suspend fun authorizeQuickConnect(code: String): Boolean =
            withContext(ioDispatcher) {
                val userId = current.value?.user?.id
                if (userId == null) {
                    Timber.e("No user logged in for Quick Connect authorization")
                    throw IllegalStateException("Must be logged in to authorize Quick Connect")
                }
                val response = apiClient.quickConnectApi.authorizeQuickConnect(code, userId)
                response.content
            }

        /**
         * Update [currentUserDto] by querying the server
         */
        suspend fun updateUserDto() {
            val userDto by apiClient.userApi.getCurrentUser()
            updateUserDto(userDto)
            if (BuildConfig.KID_PROFILES_ENABLED) {
                refreshCurrentPolicy(userDto)
            }
        }

        /**
         * Kid profiles: record a freshly fetched policy of the current user in Room (and the session ceiling,
         * so a level changed on the portal applies to this session)
         */
        private suspend fun refreshCurrentPolicy(userDto: UserDto) {
            if (userDto.policy == null) return
            // Under the switch lock: a refresh of the previous session never writes its ceiling over a newer switch
            sessionMutex.withLock {
                val cur = _current.value ?: return
                if (cur.user.id != userDto.id) return
                val refreshed = cur.user.withPolicyOf(userDto)
                if (refreshed.policyState == cur.user.policyState && refreshed.maxParentalRating == cur.user.maxParentalRating) {
                    return
                }
                // Protection first, so the Room row never says kid on an unprotected device
                recordSessionCeiling(refreshed)
                withContext(ioDispatcher) {
                    serverDao.updateUserPolicy(refreshed.rowId, refreshed.maxParentalRating, refreshed.policyState)
                }
                commitSession {
                    _current.update { if (it?.user?.id == refreshed.id) it.copy(user = refreshed) else it }
                    // The ceiling changed
                    nextEpoch()
                }
            }
        }

        private suspend fun recordSessionCeiling(user: JellyfinUser) {
            if (!BuildConfig.KID_PROFILES_ENABLED) return
            val ceiling = user.profileCeiling
            if (user.profileKind != ProfileKind.ADULT) {
                // First kid (or a profile we can't classify) admitted: this TV is protected from now on
                kidProtectionStore.markProtected(ceiling)
            }
            kidProtectionStore.setSessionCeiling(ceiling)
        }

        /**
         * Update [currentUserDto] with the specified [UserDto]
         *
         * This will only update if the [UserDto] is for the [currentUser] and replaces that same user's [UserDto], so a
         * late refresh never lands over a newer session's policy (or an ended session). Goes through the session
         * coordinator (review round 4): the same-user check and the update are one main-thread step under the
         * session lock, so they can't straddle a switch.
         */
        suspend fun updateUserDto(userDto: UserDto) {
            sessionMutex.withLock {
                commitSession {
                    _currentUserDto.update {
                        if (_current.value?.user?.id == userDto.id && it?.id == userDto.id) userDto else it
                    }
                }
            }
        }

        companion object {
            private const val INFO_SERVER = "publicInfo.server"
            private const val INFO_URL = "publicInfo.url"
            private const val INFO_NAME = "publicInfo.name"
            private const val INFO_VERSION = "publicInfo.version"
            private const val INFO_CHECKED_AT = "publicInfo.checkedAt"
            private const val PUBLIC_INFO_REFRESH_DELAY_MS = 2_000L

            internal fun hasCompatibleServerVersion(server: JellyfinServer): Boolean =
                runCatching { server.serverVersion }.getOrNull()?.let { it >= Jellyfin.minimumVersion } == true

            /** Keep the five-minute reuse window across process death, only for the exact compatible server. */
            internal fun canReuseServerInfo(
                server: JellyfinServer,
                saved: SharedPreferences,
                now: Long,
            ): Boolean {
                val checked = saved.getLong(INFO_CHECKED_AT, 0L)
                if (checked <= 0L || now - checked !in 0L until 300_000L) return false
                val version = runCatching { server.serverVersion }.getOrNull() ?: return false
                return version >= Jellyfin.minimumVersion &&
                    saved.getString(INFO_SERVER, null) == server.id.toString() &&
                    saved.getString(INFO_URL, null) == server.url &&
                    saved.getString(INFO_VERSION, null) == server.version
            }

            /** Kid content rules: how long publishing a kid session waits for the launcher rows to be cleared */
            private val LAUNCHER_CLEAR_WAIT = 3.seconds

            fun getServerSharedPreferences(context: Context): SharedPreferences =
                context.getSharedPreferences(
                    "${context.packageName}_server",
                    Context.MODE_PRIVATE,
                )

            const val SERVER_URL_KEY = "current.server"
            const val ACCESS_TOKEN_KEY = "current.accessToken"
        }
    }

/** Plan 4.2: a PIN can't be removed while kid protection is on */
private class PinRemovalBlocked : IllegalStateException("The PIN can't be removed while kid protection is on")

/**
 * [this] profile only if it is the identity that authenticated ([serverId] and [userId] match), else null
 */
fun JellyfinUser?.ifSameIdentity(
    serverId: UUID?,
    userId: UUID?,
): JellyfinUser? = this?.takeIf { serverId != null && userId != null && it.serverId == serverId && it.id == userId }

/** Whether [this] session is [serverId]/[userId]'s */
fun CurrentUser?.isIdentity(
    serverId: UUID,
    userId: UUID,
): Boolean = this != null && server.id == serverId && user.id == userId

/** Whether [this] and [other] are the same profile's session, or both no session */
fun CurrentUser?.isSameIdentity(other: CurrentUser?): Boolean =
    if (this == null || other == null) this == other else isIdentity(other.server.id, other.user.id)

/**
 * The saved profile updated with the server policy in [userDto]. A missing policy keeps the cached values (a switch
 * takes them from the saved row, review round 11).
 */
fun JellyfinUser.withPolicyOf(userDto: UserDto): JellyfinUser {
    val policy = userDto.policy ?: return this
    val maxRating = policy.maxParentalRating
    return copy(
        maxParentalRating = maxRating,
        policyState = if (maxRating != null) PolicyState.KID else PolicyState.ADULT,
    )
}

/**
 * A session a switch published and the session ceiling from before that switch. With an [owner], it is [entered]
 * only once that owner navigated into it (review round 6), and [heldSwitchId] is its switch while that journal is still
 * held open (review round 7); only read or changed on the main thread.
 */
private class Publication(
    val session: CurrentUser,
    val ceilingBefore: ProfileCeiling,
    val owner: Any?,
    var heldSwitchId: String?,
) {
    var entered: Boolean = owner == null
}

@Serializable
data class CurrentUser(
    val server: JellyfinServer,
    val user: JellyfinUser,
)
