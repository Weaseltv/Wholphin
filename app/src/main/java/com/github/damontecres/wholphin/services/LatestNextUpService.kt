@file:UseSerializers(
    UUIDSerializer::class,
    LocalDateTimeSerializer::class,
)

package com.github.damontecres.wholphin.services

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.ui.HomeItemFields
import com.github.damontecres.wholphin.util.LocalDateTimeSerializer
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.json.Json
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.tvShowsApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.MediaType
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.request.GetNextUpRequest
import org.jellyfin.sdk.model.api.request.GetResumeItemsRequest
import org.jellyfin.sdk.model.serializer.UUIDSerializer
import timber.log.Timber
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.milliseconds

/**
 * Get continue watching and next up items for users
 */
@Singleton
class LatestNextUpService private constructor(
    private val migrationPrefsProvider: (() -> SharedPreferences)?,
    private val api: ApiClient,
    private val datePlayedService: DatePlayedService,
    private val displayPreferencesService: DisplayPreferencesService,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        api: ApiClient,
        datePlayedService: DatePlayedService,
        displayPreferencesService: DisplayPreferencesService,
    ) : this(
        migrationPrefsProvider = { context.getSharedPreferences(MIGRATION_PREFS_NAME, Context.MODE_PRIVATE) },
        api = api,
        datePlayedService = datePlayedService,
        displayPreferencesService = displayPreferencesService,
    )

    internal constructor(
        api: ApiClient,
        datePlayedService: DatePlayedService,
        displayPreferencesService: DisplayPreferencesService,
    ) : this(
        migrationPrefsProvider = null,
        api = api,
        datePlayedService = datePlayedService,
        displayPreferencesService = displayPreferencesService,
    )

    private val migrationMutex = Mutex()
    private val migratedAccounts = mutableSetOf<String>()
    private val migrationPrefs by lazy { migrationPrefsProvider?.invoke() }

        /**
         * Get resume (continue watching) items for a user
         */
        suspend fun getResume(
            userId: UUID,
            limit: Int,
            includeEpisodes: Boolean,
            useSeriesForPrimary: Boolean = true,
            removals: Deferred<Map<UUID, LocalDateTime>>? = null,
        ): List<BaseItem> {
            val request =
                GetResumeItemsRequest(
                    userId = userId,
                    fields = HomeItemFields,
                    imageTypeLimit = 1,
                    limit = limit,
                    mediaTypes = listOf(MediaType.VIDEO),
                    excludeItemTypes = if (!includeEpisodes) listOf(BaseItemKind.EPISODE) else null,
                    enableTotalRecordCount = false,
                )
            val items =
                api.itemsApi
                    .getResumeItems(request)
                    .content
                    .items
                    .map { BaseItem(it, useSeriesForPrimary) }
            val removed = removals?.await() ?: getRemovedFromNextUp(userId)
            return items.filter { item ->
                val removedAt = item.data.seriesId?.let(removed::get)
                removedAt == null || item.data.userData
                    ?.lastPlayedDate
                    ?.let { it > removedAt } == true
            }
        }

        /**
         * Get next up items for a user
         */
        suspend fun getNextUp(
            userId: UUID,
            limit: Int,
            enableRewatching: Boolean,
            enableResumable: Boolean,
            maxDays: Int,
            useSeriesForPrimary: Boolean = true,
            removals: Deferred<Map<UUID, LocalDateTime>>? = null,
        ): List<BaseItem> {
            val nextUpDateCutoff =
                maxDays.takeIf { it > 0 }?.let { LocalDateTime.now().minusDays(it.toLong()) }
            val request =
                GetNextUpRequest(
                    userId = userId,
                    fields = HomeItemFields,
                    imageTypeLimit = 1,
                    parentId = null,
                    limit = limit,
                    enableResumable = enableResumable,
                    enableUserData = true,
                    enableRewatching = enableRewatching,
                    nextUpDateCutoff = nextUpDateCutoff,
                    enableTotalRecordCount = false,
                )
            // Fetch alongside the combined row's shared dismissal lookup. Apply it before exposing any titles.
            val nextUp =
                api.tvShowsApi
                    .getNextUp(request)
                    .content
                    .items
                    .map { BaseItem(it, useSeriesForPrimary) }
            val removedSeries = removals?.await() ?: getRemovedFromNextUp(userId)
            return nextUp.filter { item ->
                val removedAt = item.data.seriesId?.let(removedSeries::get)
                removedAt == null || item.data.userData
                    ?.lastPlayedDate
                    ?.let { it > removedAt } == true
            }
        }

        /**
         * Create the combined Continue Watching & Next Up items
         *
         * @see [DatePlayedService]
         */
        suspend fun buildCombined(
            resume: List<BaseItem>,
            nextUp: List<BaseItem>,
        ): List<BaseItem> =
            withContext(WholphinDispatchers.IO) {
                val start = System.currentTimeMillis()
                val semaphore = Semaphore(8)
                val deferred =
                    nextUp
                        .filter { it.data.seriesId != null }
                        .map { item ->
                            async(WholphinDispatchers.IO) {
                                try {
                                    semaphore.withPermit {
                                        datePlayedService.getLastPlayed(item)
                                    }
                                } catch (ex: Exception) {
                                    Timber.e(ex, "Error fetching %s", item.id)
                                    null
                                }
                            }
                        }

                val nextUpLastPlayed = deferred.awaitAll()
                val timestamps = mutableMapOf<UUID, LocalDateTime?>()
                nextUp.map { it.id }.zip(nextUpLastPlayed).toMap(timestamps)
                resume.forEach { timestamps[it.id] = it.data.userData?.lastPlayedDate }
                val result = (resume + nextUp).sortedByDescending { timestamps[it.id] }
                val duration = (System.currentTimeMillis() - start).milliseconds
                Timber.v("buildCombined took %s", duration)
                return@withContext result
            }

        /**
         * Remove a series from next up
         */
        suspend fun removeFromNextUp(
            userId: UUID,
            episode: BaseItem,
        ) {
            // A dismissal changes the rail, not the member's watch history/resume point.
            episode.data.seriesId?.let { seriesId ->
                migrateAlphaRemovals(userId)
                displayPreferencesService.updateDisplayPreferences(userId, client = SHARED_CLIENT) {
                    val removedIds =
                        get(REMOVED_KEY)
                            ?.let {
                                Json.decodeFromString<RemovedSeriesIds>(it).value
                            }.orEmpty()
                            .toMutableMap()
                    removedIds[seriesId] = LocalDateTime.now(ZoneOffset.UTC)
                    put(
                        REMOVED_KEY,
                        Json.encodeToString(RemovedSeriesIds(removedIds)),
                    )
                }
            }
        }

        /**
         * Get when series were removed from next up
         */
        suspend fun getRemovedFromNextUp(userId: UUID): Map<UUID, LocalDateTime> = getRemovedFromNextUp(userId) { true }

        private suspend fun getRemovedFromNextUp(
            userId: UUID,
            stillValid: () -> Boolean,
        ): Map<UUID, LocalDateTime> {
            migrateAlphaRemovals(userId, stillValid)
            if (!stillValid()) return emptyMap()
            return displayPreferencesService
                .getDisplayPreferences(userId, client = SHARED_CLIENT)
                .customPrefs[REMOVED_KEY]
                ?.let {
                    Json.decodeFromString<RemovedSeriesIds>(it).value
                }.orEmpty()
        }

        /** Import the old Alpha namespace once; never merge it back after a restore. */
        private suspend fun migrateAlphaRemovals(
            userId: UUID,
            stillValid: () -> Boolean = { true },
        ) {
            if (DisplayPreferencesService.DEFAULT_CLIENT == SHARED_CLIENT) return
            migrationMutex.withLock {
                if (!stillValid()) return
                val account = "${api.baseUrl}|$userId"
                if (account in migratedAccounts) return
                val prefs = migrationPrefs
                val prefKey = "${DisplayPreferencesService.DEFAULT_CLIENT}|$account"
                if (prefs?.getBoolean(prefKey, false) == true) {
                    migratedAccounts.add(account)
                    return
                }
                val legacy = displayPreferencesService.getDisplayPreferences(userId)
                if (!stillValid()) return
                if (legacy.customPrefs[SHARED_MIGRATION_KEY] != "1") {
                    val old =
                        legacy.customPrefs[REMOVED_KEY]
                            ?.let {
                                Json.decodeFromString<RemovedSeriesIds>(it).value
                            }.orEmpty()
                    if (old.isNotEmpty()) {
                        displayPreferencesService.updateDisplayPreferences(userId, client = SHARED_CLIENT, stillValid = stillValid) {
                            val merged =
                                get(REMOVED_KEY)
                                    ?.let {
                                        Json.decodeFromString<RemovedSeriesIds>(it).value
                                    }.orEmpty()
                                    .toMutableMap()
                            old.forEach { (id, date) ->
                                if (merged[id]?.let { it >= date } != true) merged[id] = date
                            }
                            put(REMOVED_KEY, Json.encodeToString(RemovedSeriesIds(merged)))
                        }
                    }
                    displayPreferencesService.updateDisplayPreferences(userId, stillValid = stillValid) {
                        put(SHARED_MIGRATION_KEY, "1")
                    }
                }
                if (stillValid()) {
                    migratedAccounts.add(account)
                    if (!api.baseUrl.isNullOrBlank()) {
                        prefs?.edit { putBoolean(prefKey, true) }
                    }
                }
            }
        }

        suspend fun allowSeriesRemovedFromNextUp(
            userId: UUID,
            seriesId: UUID,
            stillValid: () -> Boolean = { true },
        ) {
            migrateAlphaRemovals(userId, stillValid)
            displayPreferencesService.updateDisplayPreferences(userId, client = SHARED_CLIENT, stillValid = stillValid) {
                val ids =
                    get(REMOVED_KEY)
                        ?.let {
                            Json.decodeFromString<RemovedSeriesIds>(it).value
                        }.orEmpty()
                        .toMutableMap()
                ids.remove(seriesId)
                put(
                    REMOVED_KEY,
                    Json.encodeToString(RemovedSeriesIds(ids)),
                )
            }
        }

        suspend fun reengageSeries(
            userId: UUID,
            seriesId: UUID,
            stillValid: () -> Boolean = { true },
        ) {
            if (!stillValid()) return
            if (seriesId in getRemovedFromNextUp(userId, stillValid) && stillValid()) {
                allowSeriesRemovedFromNextUp(userId, seriesId, stillValid)
            }
        }

        /**
         * Check if user has watched a series since removing it
         *
         * @param stillValid checked before writing; false drops the result (kid profiles: the session changed)
         */
        suspend fun updateRemovedFromNextUp(
            userId: UUID,
            stillValid: () -> Boolean = { true },
        ) {
            val removed = getRemovedFromNextUp(userId, stillValid)
            val newRemoved = removed.toMutableMap()
            var changed = false
            removed.forEach { (seriesId, timestamp) ->
                if (!stillValid()) return
                val item =
                    api.itemsApi
                        .getItems(
                            userId = userId,
                            parentId = seriesId,
                            recursive = true,
                            includeItemTypes = listOf(BaseItemKind.EPISODE),
                            sortBy = listOf(ItemSortBy.DATE_PLAYED),
                            sortOrder = listOf(SortOrder.DESCENDING),
                            limit = 1,
                        ).content.items
                        .firstOrNull()
                if (item != null) {
                    val lastPlayed = item.userData?.lastPlayedDate
                    if (lastPlayed != null && lastPlayed > timestamp) {
                        Timber.v("Updating removed next up for series %s", seriesId)
                        newRemoved.remove(seriesId)
                        changed = true
                    }
                } else {
                    // Series doesn't exist anymore
                    Timber.v("Updating removed next up for missing series %s", seriesId)
                    newRemoved.remove(seriesId)
                    changed = true
                }
            }
            if (changed && stillValid()) {
                displayPreferencesService.updateDisplayPreferences(userId, client = SHARED_CLIENT, stillValid = stillValid) {
                    // The scan may have overlapped a new dismissal on another device.
                    // Remove only entries whose timestamp still matches the scanned one.
                    val current =
                        get(REMOVED_KEY)
                            ?.let {
                                Json.decodeFromString<RemovedSeriesIds>(it).value
                            }.orEmpty()
                            .toMutableMap()
                    removed.filterKeys { it !in newRemoved }.forEach { (id, timestamp) ->
                        if (current[id] == timestamp) current.remove(id)
                    }
                    put(
                        REMOVED_KEY,
                        Json.encodeToString(RemovedSeriesIds(current)),
                    )
                }
            }
        }

        companion object {
            const val REMOVED_KEY = "removeNextUp"

            // Existing customer TV storage, also used by WeaselPlex iOS/Android phone.
            const val SHARED_CLIENT = "Wholphin"
            const val SHARED_MIGRATION_KEY = "removeNextUpSharedMigration"
            private const val MIGRATION_PREFS_NAME = "next_up_alpha_migrations"
        }
    }

@Serializable
data class RemovedSeriesIds(
    val value: Map<UUID, LocalDateTime>,
)
