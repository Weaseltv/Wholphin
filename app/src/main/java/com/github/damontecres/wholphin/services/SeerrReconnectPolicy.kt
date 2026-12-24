package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.api.seerr.SeerrQuickConnectException
import com.github.damontecres.wholphin.api.seerr.infrastructure.ApiResponse
import com.github.damontecres.wholphin.api.seerr.infrastructure.ClientException
import com.github.damontecres.wholphin.api.seerr.infrastructure.ServerException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** Retry policy for automatic Requests sign-in. No media requests use this gate. */
object SeerrReconnectPolicy {
    // A refusal must outlast the server's ten-minute failed-login window.
    const val REFUSAL_COOLDOWN_MS = 15 * 60_000L
    const val FAILURE_COOLDOWN_MS = 60_000L
    const val CANCELLED_COOLDOWN_MS = 15_000L
    const val THROTTLE_COOLDOWN_MS = 2 * 60_000L
    const val MAX_COOLDOWN_MS = 60 * 60_000L

    private fun status(ex: Throwable): Int? =
        when (ex) {
            is SeerrQuickConnectException -> ex.statusCode
            is ClientException -> ex.statusCode
            is ServerException -> ex.statusCode
            else -> null
        }

    fun isRefusal(ex: Throwable) = status(ex) in listOf(401, 403)

    fun isThrottled(ex: Throwable) = status(ex) == 429

    private fun retryAfter(ex: Throwable): String? {
        val response =
            when (ex) {
                is SeerrQuickConnectException -> return ex.retryAfter
                is ClientException -> ex.response
                is ServerException -> ex.response
                else -> null
            }
        return (response as? ApiResponse<*>)
            ?.headers
            ?.entries
            ?.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
            ?.value
            ?.firstOrNull()
    }

    fun retryAt(
        ex: Throwable,
        now: Long,
    ): Long {
        val header = retryAfter(ex)?.trim()
        val fallback =
            when {
                isRefusal(ex) -> REFUSAL_COOLDOWN_MS
                isThrottled(ex) -> THROTTLE_COOLDOWN_MS
                else -> FAILURE_COOLDOWN_MS
            }
        val delay =
            header?.toLongOrNull()?.coerceIn(0L, MAX_COOLDOWN_MS / 1000L)?.times(1000L)
                ?: header?.let {
                    runCatching {
                        ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - now
                    }.getOrNull()
                }
        return now + (delay ?: fallback).coerceIn(fallback, MAX_COOLDOWN_MS)
    }

    // A bad clock or a restored preference must never lock Requests out indefinitely.
    fun mayRetry(
        retryAt: Long,
        now: Long,
    ): Boolean = retryAt - now !in 1L..MAX_COOLDOWN_MS
}
