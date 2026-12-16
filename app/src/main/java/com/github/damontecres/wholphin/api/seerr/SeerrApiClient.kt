package com.github.damontecres.wholphin.api.seerr

import com.github.damontecres.wholphin.api.seerr.infrastructure.ApiClient
import com.github.damontecres.wholphin.api.seerr.model.SearchGet200Response
import com.github.damontecres.wholphin.ui.isNotNullOrBlank
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class SeerrApiClient(
    val baseUrl: String,
    private val apiKey: String?,
    okHttpClient: OkHttpClient,
) {
    private val cookieJar = SeerrCookieJar()

    private val client =
        okHttpClient
            .newBuilder()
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
     * session cookie; nothing is persisted by the caller.
     */
    suspend fun quickConnectAuthenticate(secret: String) {
        val payload = json.encodeToString(SeerrQuickConnectSecret(secret))
        val req =
            okhttp3.Request
                .Builder()
                .url(quickConnectUrl(baseUrl, "authenticate"))
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
        return client.newCall(req).awaitQuickConnect { resp ->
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

private class SeerrCookieJar : CookieJar {
    private val cookies = mutableMapOf<String, List<Cookie>>()

    override fun saveFromResponse(
        url: HttpUrl,
        cookies: List<Cookie>,
    ) {
        cookies
            .filter { it.name == "connect.sid" }
            .groupBy { it.domain }
            .forEach { (domain, cookies) ->
                this.cookies[domain] = cookies
            }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> = this.cookies[url.host].orEmpty()

    fun hasValidCredentials(baseUrl: String): Boolean =
        baseUrl.toHttpUrlOrNull()?.host?.let { domain ->
            cookies[domain]?.any { it.expiresAt > System.currentTimeMillis() }
        } == true
}
