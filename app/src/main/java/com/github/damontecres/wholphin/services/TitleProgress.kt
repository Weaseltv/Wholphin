package com.github.damontecres.wholphin.services

import android.os.SystemClock
import com.github.damontecres.wholphin.data.model.TitleKey
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume

internal const val TITLE_TTL_MS = 60_000L
internal const val TITLE_BATCH_SIZE = 40

/** Only the title-level contract. No request or user metadata is used for these labels. */
@Serializable
internal data class TitleProgress(
    val type: String,
    val tmdbId: Int,
    val tracked: Boolean,
    val stage: String? = null,
    val detail: String? = null,
    val releaseDate: String? = null,
    val episodes: ProgressEpisodes? = null,
    val stale: Boolean = false,
) {
    val key get() = TitleKey(type, tmdbId)
}

@Serializable
private data class TitlesResponse(
    val titles: List<TitleProgress>,
)

/** One cookie session. Serialize overlapping screens so the second reads the first's cached results. */
internal class TitleProgressReader(
    private val root: HttpUrl,
    private val client: Call.Factory,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private data class Entry(
        val expires: Long,
        val value: TitleProgress?,
    )

    private val cache = mutableMapOf<TitleKey, Entry>()
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private var retryAt = 0L

    suspend fun read(
        keys: Set<TitleKey>,
        detail: Boolean,
        onAuthIssue: suspend () -> Unit,
    ): Map<TitleKey, TitleProgress> =
        mutex.withLock {
            if (keys.isEmpty()) return emptyMap()
            val time = now()
            cache.entries.removeAll { it.value.expires <= time }
            // Opening details always reads /title, even when a poster just populated /titles.
            val missing = if (detail) keys else keys - cache.keys
            for (batch in missing.chunked(if (detail) 1 else TITLE_BATCH_SIZE)) {
                if (now() < retryAt) return if (detail) emptyMap() else cached(keys)
                val url = root.newBuilder()
                if (detail) {
                    val key = batch.single()
                    url.encodedPath("/progress/v1/title/${key.type}/${key.id}")
                } else {
                    url.encodedPath("/progress/v1/titles")
                    batch.groupBy { it.type }.forEach { (type, titles) ->
                        url.addQueryParameter(type, titles.joinToString(",") { it.id.toString() })
                    }
                }
                val response = fetch(url.build(), detail)
                when (response.code) {
                    401, 403 -> {
                        cache.clear()
                        onAuthIssue()
                        return emptyMap()
                    }

                    503 -> {
                        retryAt = now() + response.retry
                    }
                }
                val byKey = response.titles.associateBy { it.key }
                val expires = now() + TITLE_TTL_MS
                // Cache misses too, including 404 during the server rollout.
                for (key in batch) cache[key] = Entry(expires, byKey[key]?.takeIf { it.tracked })
            }
            cached(keys)
        }

    private fun cached(keys: Set<TitleKey>) = keys.mapNotNull { key -> cache[key]?.value?.let { key to it } }.toMap()

    private data class Result(
        val code: Int = 0,
        val retry: Long = 0,
        val titles: List<TitleProgress> = emptyList(),
    )

    private suspend fun fetch(
        url: HttpUrl,
        detail: Boolean,
    ): Result =
        suspendCancellableCoroutine { continuation ->
            val request =
                Request
                    .Builder()
                    .url(url)
                    .header("X-WeaselPlex-Client", "tv")
                    .build()
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) = continuation.resume(Result())

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            response.use {
                                if (it.code != 200) return@use Result(it.code, retryAfter(it))
                                try {
                                    val body = it.body.string()
                                    val titles =
                                        if (detail) {
                                            listOf(json.decodeFromString<TitleProgress>(body))
                                        } else {
                                            json.decodeFromString<TitlesResponse>(body).titles
                                        }
                                    Result(it.code, titles = titles)
                                } catch (_: IOException) {
                                    Result()
                                } catch (_: IllegalArgumentException) {
                                    Result()
                                }
                            }
                        continuation.resume(result)
                    }
                },
            )
        }
}
