package com.github.damontecres.wholphin.services

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * Called under SeerrServerRepository's connect mutex. Store deadlines under local row IDs only.
 * A 429 applies to every profile using that service. A refused account only pauses itself.
 */
class SeerrSignInCooldown
    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) {
        private val preferences by lazy { context.getSharedPreferences("requests_sign_in", Context.MODE_PRIVATE) }

        private fun SharedPreferences.Editor.persist() {
            if (!commit()) Timber.w("Could not persist the Requests retry deadline")
        }

        suspend fun begin(
            serverId: Int,
            userId: Int,
        ): Boolean =
            withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis()
                val service = "server.$serverId"
                val profile = "$service.user.$userId"
                if (!SeerrReconnectPolicy.mayRetry(preferences.getLong(service, 0), now) ||
                    !SeerrReconnectPolicy.mayRetry(preferences.getLong(profile, 0), now)
                ) {
                    return@withContext false
                }
                // A force-stop can happen after the server gets the request but before it responds.
                preferences
                    .edit()
                    .remove(service)
                    .putLong(profile, now + SeerrReconnectPolicy.FAILURE_COOLDOWN_MS)
                    .persist()
                true
            }

        /** When the wait [begin] last refused for ends, or null without one */
        suspend fun waitEndsAt(
            serverId: Int,
            userId: Int,
        ): Long? =
            withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis()
                listOf("server.$serverId", "server.$serverId.user.$userId")
                    .map { preferences.getLong(it, 0) }
                    .filterNot { SeerrReconnectPolicy.mayRetry(it, now) }
                    .maxOrNull()
            }

        /** This TV stopped waiting for an attempt that the server may still count */
        suspend fun cancelled(
            serverId: Int,
            userId: Int,
        ) = withContext(NonCancellable + Dispatchers.IO) {
            preferences
                .edit()
                .putLong("server.$serverId.user.$userId", System.currentTimeMillis() + SeerrReconnectPolicy.CANCELLED_COOLDOWN_MS)
                .persist()
        }

        suspend fun finish(
            serverId: Int,
            userId: Int,
            failure: Throwable?,
        ) = withContext(NonCancellable + Dispatchers.IO) {
            val service = "server.$serverId"
            val profile = "$service.user.$userId"
            val editor = preferences.edit().remove(profile)
            if (failure != null) {
                val key = if (SeerrReconnectPolicy.isThrottled(failure)) service else profile
                editor.putLong(key, SeerrReconnectPolicy.retryAt(failure, System.currentTimeMillis()))
                editor.persist()
            } else {
                editor.apply()
            }
        }
    }
