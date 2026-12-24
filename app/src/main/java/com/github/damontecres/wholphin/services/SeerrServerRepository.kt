package com.github.damontecres.wholphin.services

import android.content.Context
import android.content.SharedPreferences
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.api.seerr.PersistedSeerrCookie
import com.github.damontecres.wholphin.api.seerr.SeerrApiClient
import com.github.damontecres.wholphin.api.seerr.SeerrQuickConnectException
import com.github.damontecres.wholphin.api.seerr.infrastructure.ClientException
import com.github.damontecres.wholphin.api.seerr.model.AuthJellyfinPostRequest
import com.github.damontecres.wholphin.api.seerr.model.AuthLocalPostRequest
import com.github.damontecres.wholphin.api.seerr.model.PublicSettings
import com.github.damontecres.wholphin.api.seerr.model.User
import com.github.damontecres.wholphin.data.SeerrServerDao
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.SeerrAuthMethod
import com.github.damontecres.wholphin.data.model.SeerrServer
import com.github.damontecres.wholphin.data.model.SeerrUser
import com.github.damontecres.wholphin.data.model.hasPermission
import com.github.damontecres.wholphin.kids.KidSessionGate
import com.github.damontecres.wholphin.services.hilt.StandardOkHttpClient
import com.github.damontecres.wholphin.ui.setup.seerr.createSeerrApiUrl
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jellyfin.sdk.model.api.ImageType
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds

/**
 * Manages saves/loading Seerr servers from the local DB. Also will update the current [SeerrApi] as needed.
 */
@Singleton
class SeerrServerRepository
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        @param:com.github.damontecres.wholphin.services.hilt.DefaultCoroutineScope private val requestScope:
            kotlinx.coroutines.CoroutineScope,
        private val seerrApi: SeerrApi,
        private val seerrServerDao: SeerrServerDao,
        private val serverRepository: ServerRepository,
        @param:StandardOkHttpClient private val okHttpClient: OkHttpClient,
        private val kidSessionGate: Provider<KidSessionGate>,
        private val signInCooldown: SeerrSignInCooldown,
    ) {
        private data class CookieScope(
            val serverId: UUID,
            val rowId: Int,
            val userId: UUID,
        )

        private enum class CookieResumeResult {
            CONNECTED,
            EXPIRED,
            FAILED,
        }

        private data class CachedPublicSettings(
            val settings: PublicSettings,
            val needsRefresh: Boolean,
        )

        private val cookieJson = Json { ignoreUnknownKeys = true }
        private val cookiePrefs: SharedPreferences? by lazy {
            runCatching { context.getSharedPreferences(COOKIE_PREFS_NAME, Context.MODE_PRIVATE) }.getOrNull()
        }

        /** The profile whose session [clear] or [set] last saw, whether or not Requests connected for it */
        @Volatile
        private var lastSessionUser: CookieScope? = null

        private val _connection =
            MutableStateFlow<SeerrConnectionStatus>(SeerrConnectionStatus.NotConfigured)
        val connection: StateFlow<SeerrConnectionStatus> = _connection

        /** When the one automatic retry of a failed or postponed sign-in is due ([retryWhenDue]), or null without one */
        private val retryAt = MutableStateFlow<Long?>(null)

        val current: Flow<CurrentSeerr?> =
            _connection.map {
                when (it) {
                    is SeerrConnectionStatus.Success -> it.current
                    is SeerrConnectionStatus.Expired -> it.current
                    else -> null
                }
            }
        val currentServer: Flow<SeerrServer?> =
            current.map { it?.server }
        val currentUser: Flow<SeerrUser?> =
            current.map { it?.user }
        val currentUserId: Flow<Int?> = current.map { it?.config?.id }

        /**
         * Whether Seerr integration is currently active of not
         */
        val active: Flow<Boolean> =
            connection.map { (it is SeerrConnectionStatus.Success || it is SeerrConnectionStatus.Expired) && seerrApi.active }

        private fun cookieKey(
            jellyfinServerId: UUID,
            jellyfinUserRowId: Int,
            jellyfinUserId: UUID,
            seerrBaseUrl: String,
        ): String = "$jellyfinServerId|$jellyfinUserRowId|$jellyfinUserId|${createSeerrApiUrl(seerrBaseUrl)}"

        private suspend fun loadPersistedCookie(
            user: JellyfinUser,
            seerrBaseUrl: String,
        ): PersistedSeerrCookie? {
            if (!seerrAllowedFor(user)) return null
            val key = cookieKey(user.serverId, user.rowId, user.id, seerrBaseUrl)
            return withContext(WholphinDispatchers.IO) {
                val raw = runCatching { cookiePrefs?.getString(key, null) }.getOrNull() ?: return@withContext null
                val parsed = runCatching { cookieJson.decodeFromString<PersistedSeerrCookie>(raw) }.getOrNull()
                if (parsed != null && parsed.isValidAt()) {
                    parsed
                } else {
                    runCatching { cookiePrefs?.edit()?.remove(key)?.apply() }
                    null
                }
            }
        }

        private fun savePersistedCookieSync(
            user: JellyfinUser,
            seerrBaseUrl: String,
            cookie: PersistedSeerrCookie,
        ) {
            if (!seerrAllowedFor(user) || !cookie.isValidAt()) return
            val key = cookieKey(user.serverId, user.rowId, user.id, seerrBaseUrl)
            runCatching {
                cookiePrefs?.edit()?.putString(key, cookieJson.encodeToString(cookie))?.apply()
            }
        }

        private fun publicSettingsKey(seerrBaseUrl: String): String = "pub|${createSeerrApiUrl(seerrBaseUrl)}"

        private fun publicSettingsTsKey(seerrBaseUrl: String): String = "pub_ts|${createSeerrApiUrl(seerrBaseUrl)}"

        private fun loadCachedPublicSettings(seerrBaseUrl: String): CachedPublicSettings? {
            val prefs = cookiePrefs ?: return null
            val ts = runCatching { prefs.getLong(publicSettingsTsKey(seerrBaseUrl), 0L) }.getOrDefault(0L)
            val age = System.currentTimeMillis() - ts
            if (ts <= 0L || age < 0L || age > PUBLIC_SETTINGS_TTL_MS) return null
            val raw = runCatching { prefs.getString(publicSettingsKey(seerrBaseUrl), null) }.getOrNull() ?: return null
            val settings = runCatching { cookieJson.decodeFromString<PublicSettings>(raw) }.getOrNull() ?: return null
            return CachedPublicSettings(settings, needsRefresh = age >= PUBLIC_SETTINGS_REFRESH_INTERVAL_MS)
        }

        private fun saveCachedPublicSettings(
            seerrBaseUrl: String,
            settings: PublicSettings,
        ) {
            runCatching {
                cookiePrefs
                    ?.edit()
                    ?.putString(publicSettingsKey(seerrBaseUrl), cookieJson.encodeToString(settings))
                    ?.putLong(publicSettingsTsKey(seerrBaseUrl), System.currentTimeMillis())
                    ?.apply()
            }
        }

        private fun refreshPublicSettingsInBackground(
            client: SeerrApiClient,
            server: SeerrServer,
            account: SeerrUser,
            userConfig: SeerrUserConfig,
            user: JellyfinUser,
            previous: PublicSettings,
        ) {
            requestScope.launch(WholphinDispatchers.IO) {
                // Defer past initial Requests background sync so settings/public never contends on the Seerr socket.
                delay(PUBLIC_SETTINGS_BACKGROUND_DELAY_MS)
                if (!seerrAllowedFor(user)) return@launch
                runCatching {
                    val fresh = client.settingsApi.settingsPublicGet()
                    saveCachedPublicSettings(server.url, fresh)
                    if (fresh != previous && seerrAllowedFor(user)) {
                        _connection.update { current ->
                            if (current is SeerrConnectionStatus.Success &&
                                current.current.server.id == server.id &&
                                current.current.user.jellyfinUserRowId == account.jellyfinUserRowId
                            ) {
                                SeerrConnectionStatus.Success(current.current.copy(serverConfig = fresh))
                            } else {
                                current
                            }
                        }
                    }
                }
            }
        }

        private fun clearPersistedCookie(
            user: JellyfinUser,
            seerrBaseUrl: String,
        ) {
            val key = cookieKey(user.serverId, user.rowId, user.id, seerrBaseUrl)
            runCatching { cookiePrefs?.edit()?.remove(key)?.apply() }
        }

        private fun clearPersistedCookiesFor(
            jellyfinUserRowId: Int,
            jellyfinServerId: UUID? = null,
        ) {
            runCatching {
                val prefs = cookiePrefs ?: return
                val allKeys = prefs.all.keys
                if (allKeys.isEmpty()) return
                val rowStr = jellyfinUserRowId.toString()
                val serverStr = jellyfinServerId?.toString()
                val matching =
                    allKeys.filter { k ->
                        val parts = k.split('|', limit = 4)
                        parts.size >= 2 && parts[1] == rowStr && (serverStr == null || parts[0] == serverStr)
                    }
                if (matching.isNotEmpty()) {
                    prefs
                        .edit()
                        .apply { matching.forEach { remove(it) } }
                        .apply()
                }
            }
        }

        /** Removes every saved cookie but [keep]'s; the cached public settings in the same file stay */
        private fun clearPersistedCookiesExcept(keep: CookieScope?) {
            runCatching {
                val prefs = cookiePrefs ?: return
                val kept = keep?.let { "${it.serverId}|${it.rowId}|${it.userId}|" }
                val others =
                    prefs.all.keys.filter { key ->
                        key.count { it == '|' } == 3 && (kept == null || !key.startsWith(kept))
                    }
                if (others.isNotEmpty()) {
                    prefs
                        .edit()
                        .apply { others.forEach { remove(it) } }
                        .apply()
                }
            }
        }

        private fun attachCookiePersistence(
            client: SeerrApiClient,
            user: JellyfinUser,
            seerrBaseUrl: String,
        ) {
            client.currentSessionCookie()?.let { savePersistedCookieSync(user, seerrBaseUrl, it) }
            client.onCookieUpdated = { updated ->
                if (seerrAllowedFor(user)) {
                    savePersistedCookieSync(user, seerrBaseUrl, updated)
                }
            }
        }

        fun clear() {
            val previous = lastSessionUser
            val current = serverRepository.currentUser?.let { CookieScope(it.serverId, it.rowId, it.id) }
            lastSessionUser = current
            // No session yet at app start is not a sign-out: the saved cookie is what makes the first connect quick
            if (current != previous) {
                requestScope.launch(WholphinDispatchers.IO) { clearPersistedCookiesExcept(current) }
            }
            _connection.update { SeerrConnectionStatus.NotConfigured }
            retryAt.value = null
            seerrApi.update("", null)
        }

        fun error(
            server: SeerrServer,
            user: SeerrUser,
            exception: Exception,
        ) {
            _connection.update { SeerrConnectionStatus.Error(server, user, exception) }
            seerrApi.update("", null)
        }

        /**
         * WeaselFin: whether [user] may use Seerr at all. Kid profiles never may; see
         * [SeerrKidGuard]. [user] must also still be the current session, so a sign-in
         * started for one profile never lands in another's. With kid profiles on, the
         * session must also not be a kid (or unknown) session per [KidSessionGate]
         * (plan 4.4). Upstream flavors are unaffected.
         */
        private fun seerrAllowedFor(user: JellyfinUser?): Boolean {
            if (BuildConfig.FLAVOR != "weaselfin") return true
            val current = serverRepository.currentUser
            val allowed =
                user != null &&
                    current != null &&
                    current.serverId == user.serverId &&
                    current.id == user.id &&
                    SeerrKidGuard.isConfirmedAdult(user.id, serverRepository.currentUserDto) &&
                    !(BuildConfig.KID_PROFILES_ENABLED && kidSessionGate.get().isKidSession.value)
            if (!allowed) Timber.i("Seerr skipped: not a confirmed adult profile, or the session changed")
            return allowed
        }

        /**
         * A sign-in finished after the session changed: publish nothing for it, and take
         * Seerr down if the new session may not have it (a kid, or no profile)
         */
        private fun dropStale() {
            Timber.i("Dropping a Seerr result for a profile that is no longer the session")
            if (!seerrAllowedFor(serverRepository.currentUser)) clear()
        }

        /**
         * Publishes the Seerr session of [forUser], the Jellyfin profile whose sign-in
         * produced it; nothing is published if that is no longer the session.
         */
        suspend fun set(
            server: SeerrServer,
            user: SeerrUser,
            userConfig: SeerrUserConfig,
            forUser: JellyfinUser? = serverRepository.currentUser,
            prefetchedSettings: PublicSettings? = null,
        ) {
            // Last line of defence: never publish a Seerr session for a kid profile.
            if (!seerrAllowedFor(forUser)) {
                forUser?.let { clearPersistedCookiesFor(it.rowId, it.serverId) }
                dropStale()
                return
            }
            val publicSettings = prefetchedSettings ?: seerrApi.api.settingsApi.settingsPublicGet()
            if (serverRepository.currentUser?.rowId != user.jellyfinUserRowId) return
            // The session may have changed during that request
            if (!seerrAllowedFor(forUser)) {
                forUser?.let { clearPersistedCookiesFor(it.rowId, it.serverId) }
                dropStale()
                return
            }
            lastSessionUser = forUser?.let { CookieScope(it.serverId, it.rowId, it.id) }
            _connection.update {
                SeerrConnectionStatus.Success(
                    CurrentSeerr(server, user, userConfig, publicSettings),
                )
            }
        }

        suspend fun addAndChangeServer(
            url: String,
            apiKey: String,
        ) {
            if (!seerrAllowedFor(serverRepository.currentUser)) return
            var server = seerrServerDao.getServer(url)
            if (server == null) {
                seerrServerDao.addServer(SeerrServer(url = url))
                server = seerrServerDao.getServer(url)
            }
            server?.server?.let { server ->
                serverRepository.currentUser?.let { jellyfinUser ->
                    // TODO test api key
                    val user =
                        SeerrUser(
                            jellyfinUserRowId = jellyfinUser.rowId,
                            serverId = server.id,
                            authMethod = SeerrAuthMethod.API_KEY,
                            username = null,
                            password = null,
                            credential = apiKey,
                        )
                    seerrServerDao.addUser(user)

                    seerrApi.update(server.url, apiKey)
                    val userConfig = seerrApi.api.usersApi.authMeGet()
                    set(server, user, userConfig, jellyfinUser)
                }
            }
        }

        suspend fun addAndChangeServer(
            url: String,
            authMethod: SeerrAuthMethod,
            username: String,
            password: String,
        ) {
            if (!seerrAllowedFor(serverRepository.currentUser)) return
            var server = seerrServerDao.getServer(url)
            if (server == null) {
                seerrServerDao.addServer(SeerrServer(url = url))
                server = seerrServerDao.getServer(url)
            }
            server?.server?.let { server ->
                serverRepository.currentUser?.let { jellyfinUser ->
                    // TODO Need to update server early so that cookies are saved
                    seerrApi.update(server.url, null)
                    val userConfig = seerrLogin(seerrApi.api, authMethod, username, password)

                    val user =
                        SeerrUser(
                            jellyfinUserRowId = jellyfinUser.rowId,
                            serverId = server.id,
                            authMethod = authMethod,
                            username = username,
                            password = password,
                            credential = null,
                        )
                    seerrServerDao.addUser(user)
                    if (seerrAllowedFor(jellyfinUser)) {
                        attachCookiePersistence(seerrApi.api, jellyfinUser, server.url)
                    }
                    set(server, user, userConfig, jellyfinUser)
                }
            }
        }

        private val connectMutex = Mutex()

        private suspend fun pinnedServer(): SeerrServer? {
            if (BuildConfig.DEFAULT_SEERR_URL.isBlank()) return null
            val url = createSeerrApiUrl(BuildConfig.DEFAULT_SEERR_URL)
            seerrServerDao.getServer(url)?.let { return it.server }
            seerrServerDao.addServer(SeerrServer(url = url))
            return seerrServerDao.getServer(url)?.server
        }

        private suspend fun tryResumeWithCookie(
            user: JellyfinUser,
            server: SeerrServer,
            account: SeerrUser,
            existing: SeerrUser?,
            savedCookie: PersistedSeerrCookie,
        ): CookieResumeResult {
            if (!seerrAllowedFor(user)) return CookieResumeResult.FAILED
            seerrApi.update(server.url, account.credential)
            val client = seerrApi.api
            if (!client.seedSessionCookie(savedCookie)) {
                clearPersistedCookie(user, server.url)
                return CookieResumeResult.EXPIRED
            }
            return try {
                // Sequential on a cold socket avoids opening 2 competing TLS sockets to the Seerr
                // proxy (which caused 10s read timeouts). Reuse cached PublicSettings for 1-RTT
                // connect and refresh PublicSettings silently over the already-warm HTTP/2 socket.
                val me = client.usersApi.authMeGet()
                val cachedSettings = loadCachedPublicSettings(server.url)
                val publicSettings =
                    cachedSettings?.settings ?: client.settingsApi.settingsPublicGet().also {
                        saveCachedPublicSettings(server.url, it)
                    }
                if (!seerrAllowedFor(user)) {
                    clearPersistedCookiesFor(user.rowId, user.serverId)
                    dropStale()
                    return CookieResumeResult.FAILED
                }
                if (existing == null) seerrServerDao.addUser(account)
                attachCookiePersistence(client, user, server.url)
                set(server, account, me, user, publicSettings)
                if (cachedSettings?.needsRefresh == true) {
                    refreshPublicSettingsInBackground(client, server, account, me, user, cachedSettings.settings)
                }
                CookieResumeResult.CONNECTED
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                val code = (ex as? ClientException)?.statusCode
                if (code == 401 || code == 403) {
                    Timber.d("Persisted Seerr session rejected (HTTP %s); falling back to login", code)
                    client.clearCookies()
                    clearPersistedCookie(user, server.url)
                    CookieResumeResult.EXPIRED
                } else {
                    if (SeerrReconnectPolicy.isThrottled(ex)) {
                        signInCooldown.finish(server.id, user.rowId, ex)
                    }
                    Timber.w(ex, "Persisted Seerr session resume failed")
                    when {
                        !seerrAllowedFor(user) -> dropStale()
                        existing == null -> clear()
                        else -> error(server, existing, ex)
                    }
                    CookieResumeResult.FAILED
                }
            }
        }

        /** Asks [retryWhenDue] for one more sign-in once the wait [signInCooldown] keeps for [user] is over */
        private suspend fun scheduleRetry(
            server: SeerrServer,
            user: JellyfinUser,
        ) {
            val due =
                signInCooldown.waitEndsAt(server.id, user.rowId)
                    ?: (System.currentTimeMillis() + SeerrReconnectPolicy.FAILURE_COOLDOWN_MS)
            if (seerrAllowedFor(user)) retryAt.value = due
        }

        /**
         * Runs while the app is in the foreground: signs in once more when the wait after a failed sign-in ends. A retry
         * that fails too schedules nothing, so an account the server refuses is never tried over and over; the next one
         * waits for the customer to come back to the app or to pick a profile.
         */
        suspend fun retryWhenDue() {
            retryAt.collectLatest { due ->
                if (due == null) return@collectLatest
                delay((due - System.currentTimeMillis()).coerceIn(0L, SeerrReconnectPolicy.MAX_COOLDOWN_MS) + RETRY_MARGIN_MS)
                // Taking the retry changes [retryAt], which would cancel a sign-in running in here
                requestScope.launch {
                    if (retryAt.compareAndSet(due, null)) reconnectIfNeeded(automatic = true)
                }
            }
        }

        /** First-time provisioning, user switches and foreground retries share one sign-in gate. */
        suspend fun connectForUser(user: JellyfinUser): Boolean = connectForUser(user, automatic = false)

        /** [automatic]: this is the retry of [retryWhenDue], which is not followed by another one */
        private suspend fun connectForUser(
            user: JellyfinUser,
            automatic: Boolean,
        ): Boolean =
            connectMutex.withLock {
                // This sign-in takes the place of a retry still waiting
                retryAt.value = null
                if (!seerrAllowedFor(user)) {
                    clearPersistedCookiesFor(user.rowId, user.serverId)
                    clear()
                    return@withLock false
                }
                val connected = (connection.value as? SeerrConnectionStatus.Success)?.current
                if (connected?.user?.jellyfinUserRowId == user.rowId) return@withLock true
                if (connected != null) clear()

                // Confirmed adult session only: overlap SharedPreferences XML load and OS DNS resolution
                // with the local Room account/server lookup so authMeGet avoids cold local + DNS waits.
                requestScope.launch(WholphinDispatchers.IO) { cookiePrefs }
                if (!PerfFeatures.benchmark && BuildConfig.DEFAULT_SEERR_URL.isNotBlank()) {
                    BuildConfig.DEFAULT_SEERR_URL.toHttpUrlOrNull()?.host?.let { host ->
                        requestScope.launch(WholphinDispatchers.IO) {
                            runCatching { okHttpClient.dns.lookup(host) }
                        }
                    }
                }
                val existing = seerrServerDao.getUsersByJellyfinUser(user.rowId).lastOrNull()
                val server =
                    if (existing == null) {
                        pinnedServer() ?: return@withLock false
                    } else {
                        seerrServerDao.getServer(existing.serverId)?.server ?: return@withLock false
                    }
                val account =
                    existing ?: SeerrUser(
                        jellyfinUserRowId = user.rowId,
                        serverId = server.id,
                        authMethod = SeerrAuthMethod.QUICK_CONNECT,
                        username = null,
                        password = null,
                        credential = null,
                    )

                // Fast path (1 RTT): reuse a valid unexpired persisted connect.sid for this confirmed adult.
                if (account.authMethod != SeerrAuthMethod.API_KEY) {
                    val savedCookie = loadPersistedCookie(user, server.url)
                    if (savedCookie != null) {
                        when (tryResumeWithCookie(user, server, account, existing, savedCookie)) {
                            CookieResumeResult.CONNECTED -> {
                                return@withLock true
                            }

                            CookieResumeResult.FAILED -> {
                                if (!automatic) scheduleRetry(server, user)
                                return@withLock false
                            }

                            CookieResumeResult.EXPIRED -> {
                                Unit
                            } // Stale cookie cleared; fall through to cooldown-gated login.
                        }
                    }
                }

                if (!signInCooldown.begin(server.id, user.rowId)) {
                    Timber.d("Requests sign-in deferred until the retry deadline")
                    // Nothing was sent, so this doesn't use up the one automatic retry
                    scheduleRetry(server, user)
                    return@withLock false
                }
                if (!seerrAllowedFor(user)) {
                    // Nothing was sent
                    signInCooldown.finish(server.id, user.rowId, null)
                    return@withLock false
                }
                try {
                    seerrApi.update(server.url, account.credential)
                    val client = seerrApi.api
                    val userConfig =
                        seerrLogin(
                            client,
                            account.authMethod,
                            account.username,
                            account.password,
                        ) { code ->
                            serverRepository.authorizeQuickConnect(code)
                        }
                    val cachedSettings = loadCachedPublicSettings(server.url)
                    val publicSettings =
                        cachedSettings?.settings ?: client.settingsApi.settingsPublicGet().also {
                            saveCachedPublicSettings(server.url, it)
                        }
                    if (existing == null) seerrServerDao.addUser(account)
                    if (account.authMethod != SeerrAuthMethod.API_KEY && seerrAllowedFor(user)) {
                        attachCookiePersistence(client, user, server.url)
                    }
                    set(server, account, userConfig, user, publicSettings)
                    if (cachedSettings?.needsRefresh == true) {
                        refreshPublicSettingsInBackground(client, server, account, userConfig, user, cachedSettings.settings)
                    }
                } catch (ex: CancellationException) {
                    // A profile change or the closing app stopped this sign-in. The next one need not wait the whole time,
                    // but the server may still have counted this one. The longer deadline stays for an app that was killed.
                    if (!currentCoroutineContext().isActive) signInCooldown.cancelled(server.id, user.rowId)
                    throw ex
                } catch (ex: Exception) {
                    clearPersistedCookie(user, server.url)
                    signInCooldown.finish(server.id, user.rowId, ex)
                    Timber.w(ex, "Requests sign-in failed")
                    when {
                        !seerrAllowedFor(user) -> dropStale()
                        existing == null -> clear()
                        else -> error(server, existing, ex)
                    }
                    if (!automatic) scheduleRetry(server, user)
                    return@withLock false
                }
                signInCooldown.finish(server.id, user.rowId, null)
                true
            }

        /**
         * WeaselFin: run the Seerr sign-in again if the app is not connected. Called
         * when the activity comes (back) to the foreground, so a TV that was refused
         * or could not reach the request server while it sat on the home screen
         * recovers on its own once the server accepts it, instead of staying without
         * Requests until the app is killed and relaunched. Throttled by
         * [SeerrReconnectPolicy] through [connectForUser].
         */
        fun expireAndReconnect(expected: CurrentSeerr) {
            requestScope.launch {
                val user = serverRepository.currentUser ?: return@launch
                val expired =
                    connectMutex.withLock {
                        if ((connection.value as? SeerrConnectionStatus.Success)?.current !== expected ||
                            user.rowId != expected.user.jellyfinUserRowId
                        ) {
                            return@withLock false
                        }
                        _connection.value = SeerrConnectionStatus.Expired(expected)
                        clearPersistedCookie(user, expected.server.url)
                        true
                    }
                if (expired && expected.user.authMethod in listOf(SeerrAuthMethod.QUICK_CONNECT, SeerrAuthMethod.API_KEY) &&
                    serverRepository.currentUser?.rowId == user.rowId
                ) {
                    connectForUser(user)
                }
            }
        }

        suspend fun reconnectIfNeeded(): Boolean = reconnectIfNeeded(automatic = false)

        private suspend fun reconnectIfNeeded(automatic: Boolean): Boolean {
            if (BuildConfig.DEFAULT_SEERR_URL.isBlank() &&
                connection.value is SeerrConnectionStatus.NotConfigured
            ) {
                // Upstream flavours with nothing configured: there is nothing to retry.
                return false
            }
            if (connection.value is SeerrConnectionStatus.Success) return false
            val expired = connection.value as? SeerrConnectionStatus.Expired
            if (expired != null &&
                expired.current.user.authMethod !in listOf(SeerrAuthMethod.QUICK_CONNECT, SeerrAuthMethod.API_KEY)
            ) {
                return false
            }
            val user = serverRepository.currentUser ?: return false
            if (!seerrAllowedFor(user)) return false
            return connectForUser(user, automatic)
        }

        suspend fun testConnection(
            authMethod: SeerrAuthMethod,
            url: String,
            username: String?,
            passwordOrApiKey: String,
        ): LoadingState {
            val apiKey = passwordOrApiKey.takeIf { authMethod == SeerrAuthMethod.API_KEY }
            val api =
                SeerrApiClient(
                    createSeerrApiUrl(url),
                    apiKey,
                    okHttpClient
                        .newBuilder()
                        .connectTimeout(2.seconds)
                        .readTimeout(6.seconds)
                        .build(),
                )
            seerrLogin(api, authMethod, username, passwordOrApiKey)
            return LoadingState.Success
        }

        suspend fun removeServerForCurrentUser(): Boolean {
            val user =
                when (val conn = connection.first()) {
                    SeerrConnectionStatus.NotConfigured -> return false
                    is SeerrConnectionStatus.Error -> conn.user
                    is SeerrConnectionStatus.Expired -> conn.current.user
                    is SeerrConnectionStatus.Success -> conn.current.user
                }
            clearPersistedCookiesFor(user.jellyfinUserRowId, serverRepository.currentUser?.serverId)
            val rows = seerrServerDao.deleteUser(user)
            clear()
            return rows > 0
        }

        companion object {
            private const val COOKIE_PREFS_NAME = "seerr_session_cookies"

            /** So a retry never lands just before its own deadline */
            private const val RETRY_MARGIN_MS = 1_000L
            private const val PUBLIC_SETTINGS_TTL_MS = 24L * 60L * 60L * 1000L
            private const val PUBLIC_SETTINGS_REFRESH_INTERVAL_MS = 6L * 60L * 60L * 1000L
            private const val PUBLIC_SETTINGS_BACKGROUND_DELAY_MS = 5_000L
        }
    }

/**
 * A [SeerrUser] config
 */
typealias SeerrUserConfig = User

sealed interface SeerrConnectionStatus {
    data object NotConfigured : SeerrConnectionStatus

    data class Expired(
        val current: CurrentSeerr,
    ) : SeerrConnectionStatus

    data class Error(
        val server: SeerrServer,
        val user: SeerrUser,
        val ex: Exception,
    ) : SeerrConnectionStatus

    data class Success(
        val current: CurrentSeerr,
    ) : SeerrConnectionStatus
}

data class CurrentSeerr(
    val server: SeerrServer,
    val user: SeerrUser,
    val config: SeerrUserConfig,
    val serverConfig: PublicSettings,
)

/**
 * WeaselFin: the whole silent Quick Connect exchange.
 *
 * 1. ask Seerr to start Quick Connect  -> it returns a code and a secret
 * 2. approve that code against Jellyfin using the token this device ALREADY holds
 * 3. hand the secret back to Seerr     -> it issues a normal per-user session
 *
 * 🛑 SECURITY: [authorizeCode] is only ever called with the code returned by step 1
 * in this same invocation. The code is never read from user input, an intent, a
 * notification or storage, and never leaves this function — so the app cannot be
 * induced to approve an attacker's Quick Connect request.
 *
 * The whole exchange is bounded by [QUICK_CONNECT_TIMEOUT_MS] so a server that
 * accepts the connection but never answers surfaces an error instead of hanging a
 * TV on a spinner.
 */
private const val QUICK_CONNECT_TIMEOUT_MS = 20_000L

suspend fun seerrQuickConnectLogin(
    client: SeerrApiClient,
    authorizeCode: suspend (String) -> Boolean,
): User =
    withTimeoutOrNull(QUICK_CONNECT_TIMEOUT_MS) {
        val started = client.quickConnectInitiate()
        require(started.code.isNotBlank() && started.secret.isNotBlank()) {
            "Media server returned an incomplete Quick Connect response."
        }
        Timber.i("Seerr Quick Connect initiated; approving our own code")

        if (!authorizeCode(started.code)) {
            throw SeerrQuickConnectException(
                "Could not approve the request service automatically.",
            )
        }
        val authenticated = client.quickConnectAuthenticate(started.secret)?.takeIf { it.id > 0 && it.permissions != null }
        authenticated ?: client.usersApi.authMeGet()
    } ?: throw SeerrQuickConnectException(
        "The request service did not respond. Please try again.",
    )

suspend fun seerrLogin(
    client: SeerrApiClient,
    authMethod: SeerrAuthMethod,
    username: String?,
    password: String?,
    authorizeQuickConnect: (suspend (String) -> Boolean)? = null,
): User =
    when (authMethod) {
        SeerrAuthMethod.LOCAL -> {
            client.authApi.authLocalPost(
                AuthLocalPostRequest(
                    email = username ?: "",
                    password = password ?: "",
                ),
            )
            client.usersApi.authMeGet()
        }

        SeerrAuthMethod.JELLYFIN -> {
            client.authApi.authJellyfinPost(
                AuthJellyfinPostRequest(
                    username = username ?: "",
                    password = password ?: "",
                ),
            )
            client.usersApi.authMeGet()
        }

        SeerrAuthMethod.API_KEY -> {
            client.usersApi.authMeGet()
        }

        SeerrAuthMethod.QUICK_CONNECT -> {
            // Requires a live Jellyfin session to approve with; callers that cannot
            // supply one fail loudly here rather than silently falling back to a
            // password prompt the customer has no password for.
            val authorize =
                authorizeQuickConnect
                    ?: throw SeerrQuickConnectException(
                        "Sign in to the media server first.",
                    )
            seerrQuickConnectLogin(client, authorize)
        }
    }

fun CurrentSeerr?.imageUrlBuilder(
    imageType: ImageType,
    path: String?,
): String? {
    if (this == null) return null
    val cacheImages = serverConfig.cacheImages == true
    val base =
        if (cacheImages) {
            server.url.removeSuffix("/") + "/imageproxy/tmdb"
        } else {
            "https://image.tmdb.org"
        }
    val prefix =
        when (imageType) {
            ImageType.PRIMARY -> "/t/p/w500"
            ImageType.BACKDROP -> "/t/p/w1920_and_h1080_multi_faces"
            else -> throw IllegalArgumentException("Image type not supported: $imageType")
        }
    return "${base}${prefix}$path"
}
