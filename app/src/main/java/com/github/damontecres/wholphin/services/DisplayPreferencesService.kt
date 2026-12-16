package com.github.damontecres.wholphin.services

import android.content.Context
import com.github.damontecres.wholphin.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.displayPreferencesApi
import org.jellyfin.sdk.model.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DisplayPreferencesService
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val api: ApiClient,
    ) {
        private val mutex = Mutex()

        suspend fun getDisplayPreferences(
            userId: UUID,
            displayPreferencesId: String = DEFAULT_DISPLAY_PREF_ID,
            client: String = DEFAULT_CLIENT,
        ) = api.displayPreferencesApi
            .getDisplayPreferences(
                userId = userId,
                displayPreferencesId = displayPreferencesId,
                client = client,
            ).content

        suspend fun updateDisplayPreferences(
            userId: UUID,
            displayPreferencesId: String = DEFAULT_DISPLAY_PREF_ID,
            client: String = DEFAULT_CLIENT,
            stillValid: () -> Boolean = { true },
            block: MutableMap<String, String?>.() -> Unit,
        ) {
            mutex.withLock {
                // Background maintenance can outlive its session while queued or reading the document.
                if (!stillValid()) return
                val current = getDisplayPreferences(userId, displayPreferencesId, client)
                if (!stillValid()) return
                val customPrefs =
                    current.customPrefs.toMutableMap().apply {
                        block.invoke(this)
                    }
                if (!stillValid()) return
                api.displayPreferencesApi.updateDisplayPreferences(
                    displayPreferencesId = displayPreferencesId,
                    userId = userId,
                    client = client,
                    data = current.copy(customPrefs = customPrefs),
                )
            }
        }

        companion object {
            const val DEFAULT_DISPLAY_PREF_ID = "default"

            // Optimized Alphas and fixture runs share their usual preference namespace.
            val DEFAULT_CLIENT =
                if (BuildConfig.BUILD_TYPE != "release") {
                    "Wholphin (Debug)"
                } else {
                    "Wholphin"
                }
        }
    }
