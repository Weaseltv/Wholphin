package com.github.damontecres.wholphin.api.seerr

import com.github.damontecres.wholphin.api.seerr.infrastructure.ApiClient
import com.github.damontecres.wholphin.api.seerr.model.SearchGet200Response
import com.github.damontecres.wholphin.api.seerr.model.User
import com.github.damontecres.wholphin.ui.isNotNullOrBlank
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class SeerrApiClient(
    val baseUrl: String,
    private val apiKey: String?,
    okHttpClient: OkHttpClient,
) {
    @Volatile
    var onCookieUpdated: ((PersistedSeerrCookie) -> Unit)? = null

    private val cookieJar =
        SeerrCookieJar { saved ->
            onCookieUpdated?.invoke(PersistedSeerrCookie.from(saved))
        }

    private val client =
        okHttpClient
            .newBuilder()
            .dispatcher(Dispatcher().apply { maxRequestsPerHost = 8 })
            .cookieJar(cookieJar)
            .addInterceptor {
                Timber.d("SeerrApiClient: ${it.request().method} ${it.request().url}")
                it.proceed(
                    it
                        .request()
                        .newBuilder()
                        .apply {
                            if (apiKey.isNotNullOrBlank()) header("X-Api-Key", apiKey)
                        }.build(),
                )
            }.build()

    /**
     * Seeds a previously persisted `connect.sid` cookie into this client's cookie jar,
     * if it has not expired and matches [baseUrl].
     */
    fun seedSessionCookie(cookie: PersistedSeerrCookie): Boolean {
        if (!cookie.isValidAt()) return false
        val url = baseUrl.toHttpUrlOrNull() ?: return false
        val okCookie = runCatching { cookie.toOkHttpCookie() }.getOrNull() ?: return false
        if (!okCookie.matches(url)) return false
        cookieJar.seed(url.host, okCookie)
        return true
    }

    /** Returns the current valid `connect.sid` cookie for [baseUrl], or null if none is held. */
    fun currentSessionCookie(): PersistedSeerrCookie? = cookieJar.current(baseUrl)?.let(PersistedSeerrCookie::from)

    /** Clears all cookies held by this client (for example after 401/403). */
    fun clearCookies() {
        cookieJar.clear()
    }

    // Live progress uses only the existing personal cookie, never API-key impersonation.
    val hasProgressSession: Boolean
        get() = apiKey.isNullOrBlank() && cookieJar.hasValidCredentials(baseUrl)

    val progressStreamClient: OkHttpClient by lazy {
        client
            .newBuilder()
            .callTimeout(0, TimeUnit.SECONDS)
            .readTimeout(40, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                chain.proceed(
                    chain
                        .request()
                        .newBuilder()
                        .removeHeader("X-Api-Key")
                        .removeHeader("X-API-User")
                        .build(),
                )
            }.build()
    }
    val progressSnapshotClient: OkHttpClient by lazy {
        progressStreamClient
            .newBuilder()
            .callTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    val hasValidCredentials: Boolean
        get() =
            apiKey.isNotNullOrBlank() ||
                cookieJar.hasValidCredentials(baseUrl)

    private fun <T : ApiClient> create(initializer: (String, Call.Factory) -> T): Lazy<T> =
        lazy {
            initializer.invoke(baseUrl, client)
        }

    val authApi by create(::AuthApi)
    val blacklistApi by create(::BlacklistApi)
    val collectionApi by create(::CollectionApi)
    val issueApi by create(::IssueApi)
    val mediaApi by create(::MediaApi)
    val moviesApi by create(::MoviesApi)
    val otherApi by create(::OtherApi)
    val overrideruleApi by create(::OverrideruleApi)
    val personApi by create(::PersonApi)
    val publicApi by create(::PublicApi)

    // Polling and actions keep this session's credentials but are bounded and never retry a transport failure.
    val requestApi: RequestApi by lazy {
        RequestApi(
            baseUrl,
            client
                .newBuilder()
                .callTimeout(30, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build(),
        )
    }
    val searchApi by create(::SearchApi)

    // Request searches should fail promptly without changing discovery or sign-in timeouts.
    // Deriving from client preserves this session's cookies, API key and connection pool.
    private val requestSearchApi: SearchApi by lazy {
        SearchApi(
            baseUrl,
            client
                .newBuilder()
                .callTimeout(15, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .addNetworkInterceptor { chain ->
                    val response = chain.proceed(chain.request())
                    // OkHttp retries 503 + Retry-After: 0 even with connection retries off.
                    // Let the Requests page offer Retry instead of repeating the search.
                    if (response.code == 503 && response.header("Retry-After")?.toIntOrNull() == 0) {
                        response.newBuilder().removeHeader("Retry-After").build()
                    } else {
                        response
                    }
                }.build(),
        )
    }

    suspend fun search(
        query: String,
        page: Int = 1,
    ): SearchGet200Response = requestSearchApi.searchGet(query = query.trim(), page = page)

    val serviceApi by create(::ServiceApi)
    val settingsApi by create(::SettingsApi)
    val tmdbApi by create(::TmdbApi)
    val tvApi by create(::TvApi)
    val usersApi by create(::UsersApi)
    val watchlistApi by create(::WatchlistApi)

    /**
     * WeaselFin: Seerr's Quick Connect login endpoints.
     *
     * These exist in stock Seerr (server/routes/auth.ts) but are absent from the
     * generated client, whose OpenAPI spec predates them. They are therefore called
     * directly — deliberately through the SAME OkHttp instance as everything else, so
     * the session cookie Seerr sets on success lands in the shared cookie jar and every
     * later call is authenticated exactly as if the user had typed a password.
     *
     * Timeouts are inherited from the shared client, so a server that never answers
     * fails rather than hanging.
     *
     * 🛑 baseUrl ALREADY ENDS IN /api/v1 (see createSeerrApiUrl), which is why the paths
     * below start at /auth and not /api/v1/auth. Adding the prefix here produced
     * .../api/v1/api/v1/auth/... -> 404 -> the flow failed silently and Seerr never
     * connected. Same doubled-segment fingerprint as the qBittorrent mount bug.
     */
    suspend fun quickConnectInitiate(): SeerrQuickConnect {
        val req =
            okhttp3.Request
                .Builder()
                .url(quickConnectUrl(baseUrl, "initiate"))
                .post(ByteArray(0).toRequestBody(null, 0, 0))
                .build()
        return client.newCall(req).awaitQuickConnect { resp ->
            val body = resp.body.string()
            if (!resp.isSuccessful) {
                throw SeerrQuickConnectException(
                    when (resp.code) {
                        403 -> "Quick Connect is not enabled on the media server."
                        else -> "Could not start Quick Connect (HTTP ${resp.code})."
                    },
                    resp.code,
                    resp.header("Retry-After"),
                )
            }
            json.decodeFromString<SeerrQuickConnect>(body)
        }
    }

    /**
     * Exchanges an approved secret for a Seerr session. The cookie jar captures the
     * session cookie. Returns the authenticated [User] parsed from the 200 response body
     * when present, or null if empty/unparseable (caller falls back to `authMeGet`).
     */
    suspend fun quickConnectAuthenticate(secret: String): User? {
        val payload = json.encodeToString(SeerrQuickConnectSecret(secret))
        val req =
            okhttp3.Request
                .Builder()
                .url(quickConnectUrl(baseUrl, "authenticate"))
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
        return client.newCall(req).awaitQuickConnect { resp ->
            val body = resp.body.string()
            if (!resp.isSuccessful) {
                throw SeerrQuickConnectException(
                    when (resp.code) {
                        403 -> "This account is not permitted to use the request service."
                        else -> "Quick Connect sign-in was rejected (HTTP ${resp.code})."
                    },
                    resp.code,
                    resp.header("Retry-After"),
                )
            }
            body
                .takeIf { it.isNotBlank() }
                ?.let { runCatching { json.decodeFromString<User>(it) }.getOrNull() }
        }
    }

    // Keep the call cancellable through the body read. Deliver failures as values so a profile
    // switch before resumption still propagates cancellation instead of a sign-in failure.
    private suspend fun <T> Call.awaitQuickConnect(read: (Response) -> T): T =
        suspendCancellableCoroutine<Result<T>> { continuation ->
            continuation.invokeOnCancellation { this@awaitQuickConnect.cancel() }
            if (!continuation.isActive) return@suspendCancellableCoroutine
            enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        continuation.resume(Result.failure(e))
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        continuation.resume(runCatching { response.use(read) })
                    }
                },
            )
        }.getOrThrow()

    private val json = Json { ignoreUnknownKeys = true }
}

@Serializable
data class SeerrQuickConnect(
    val code: String,
    val secret: String,
)

@Serializable
private data class SeerrQuickConnectSecret(
    val secret: String,
)

/**
 * Builds a Quick Connect endpoint URL.
 *
 * 🛑 [baseUrl] ALREADY ENDS IN `/api/v1` — see `createSeerrApiUrl`, and note the generated
 * client declares its paths as `/auth/jellyfin`, not `/api/v1/auth/jellyfin`. Prefixing
 * again here yields `/api/v1/api/v1/...`, which 404s; the connect then fails silently and
 * Seerr never signs in. Extracted so a test can hold that invariant.
 */
internal fun quickConnectUrl(
    baseUrl: String,
    endpoint: String,
): String = "${baseUrl.removeSuffix("/")}/auth/jellyfin/quickconnect/$endpoint"

/**
 * Carries a message fit to show a customer on a TV, never a raw stack trace.
 * [statusCode] is the HTTP status Seerr answered with, when there was one, so
 * callers can tell a refusal (401/403: this account is not allowed in) from a
 * server that is down. See [SeerrReconnectPolicy].
 */
class SeerrQuickConnectException(
    message: String,
    val statusCode: Int? = null,
    val retryAfter: String? = null,
) : Exception(message)

@Serializable
data class PersistedSeerrCookie(
    val value: String,
    val domain: String,
    val path: String = "/",
    val expiresAt: Long,
    val secure: Boolean = true,
    val httpOnly: Boolean = true,
    val hostOnly: Boolean = true,
) {
    fun isValidAt(nowMillis: Long = System.currentTimeMillis()): Boolean =
        value.isNotBlank() && domain.isNotBlank() && expiresAt > nowMillis

    fun toOkHttpCookie(): Cookie =
        Cookie
            .Builder()
            .name("connect.sid")
            .value(value)
            .path(path)
            .expiresAt(expiresAt)
            .apply {
                if (hostOnly) hostOnlyDomain(domain) else domain(domain)
                if (secure) secure()
                if (httpOnly) httpOnly()
            }.build()

    companion object {
        fun from(cookie: Cookie): PersistedSeerrCookie =
            PersistedSeerrCookie(
                value = cookie.value,
                domain = cookie.domain,
                path = cookie.path,
                expiresAt = cookie.expiresAt,
                secure = cookie.secure,
                httpOnly = cookie.httpOnly,
                hostOnly = cookie.hostOnly,
            )
    }
}

private class SeerrCookieJar(
    private val onSaved: (Cookie) -> Unit = {},
) : CookieJar {
    private val cookies = ConcurrentHashMap<String, List<Cookie>>()

    override fun saveFromResponse(
        url: HttpUrl,
        cookies: List<Cookie>,
    ) {
        val sessionCookies = cookies.filter { it.name == "connect.sid" }
        if (sessionCookies.isEmpty()) return
        sessionCookies
            .groupBy { it.domain }
            .forEach { (domain, list) ->
                this.cookies[domain] = list
            }
        if (sessionCookies.none { it.domain == url.host }) {
            this.cookies[url.host] = sessionCookies
        }
        sessionCookies
            .lastOrNull()
            ?.takeIf { it.expiresAt > System.currentTimeMillis() }
            ?.let(onSaved)
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        return this.cookies[url.host].orEmpty().filter { it.expiresAt > now && it.matches(url) }
    }

    fun seed(
        host: String,
        cookie: Cookie,
    ) {
        cookies[host] = listOf(cookie)
        if (cookie.domain != host) cookies[cookie.domain] = listOf(cookie)
    }

    fun current(baseUrl: String): Cookie? {
        val url = baseUrl.toHttpUrlOrNull() ?: return null
        val now = System.currentTimeMillis()
        return cookies[url.host]?.lastOrNull { it.expiresAt > now && it.matches(url) }
    }

    fun clear() {
        cookies.clear()
    }

    fun hasValidCredentials(baseUrl: String): Boolean = current(baseUrl) != null
}
