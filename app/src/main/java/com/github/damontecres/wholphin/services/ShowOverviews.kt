package com.github.damontecres.wholphin.services

import android.content.Context
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemKind
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.minutes

/**
 * Shows' overviews, for the banner or details header of a season without one of its own (owner 2026-12-09: "with the
 * season's description, else the show's"). Each show's is asked for once per profile while the app runs and kept (""
 * for a show without one); a request that failed is tried again on a later header after [RETRY_AFTER]. Recently Added TV Shows
 * cards bring their show's with the row ([RecentlyAddedShows]), so they aren't asked for here.
 */
@Singleton
class ShowOverviews
    @Inject
    constructor(
        private val api: ApiClient,
        private val serverRepository: ServerRepository,
    ) {
        private val lock = Any()

        /** The profile signed in now (exposed for tests); another one starts the overviews over */
        internal var currentUser: () -> UUID? = { serverRepository.currentUser?.id }

        /** The profile the overviews are for */
        private var userId: UUID? = null

        /** Overviews by show, the [MAX_SHOWS] last used */
        private val overviews =
            object : LinkedHashMap<UUID, String>(16, .75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<UUID, String>?) = size > MAX_SHOWS
            }

        /** Who waits for each show being fetched */
        private val waiting = HashMap<UUID, MutableList<(String) -> Unit>>()

        private val failedAt = HashMap<UUID, Long>()

        /** Exposed for tests */
        internal var scope = CoroutineScope(SupervisorJob())

        /** Exposed for tests */
        internal var clock: () -> Long = System::currentTimeMillis

        /** [seriesId]'s overview if it has been fetched ("" for a show without one), else null */
        fun cached(seriesId: UUID): String? =
            synchronized(lock) {
                forCurrentUser()
                overviews[seriesId]
            }

        /** Starts over for another profile: a show hidden from one (none to give) can have an overview for the next */
        private fun forCurrentUser(): UUID? {
            val user = currentUser()
            if (user != userId) {
                userId = user
                overviews.clear()
                failedAt.clear()
            }
            return user
        }

        /**
         * The overview a banner or details header shows for [item]: its own; else, for a Recently Added TV Shows card,
         * its show's as loaded with the row; else, for a season, its show's. A season's show not fetched yet is asked
         * for, and [onLoaded] is called on the main thread if it has one, for the header to show [item] again.
         */
        fun headerOverview(
            item: BaseItem?,
            onLoaded: () -> Unit,
        ): String? {
            if (item == null) return null
            item.data.overview
                ?.takeIf { it.isNotBlank() }
                ?.let { return it }
            item.recentlyAdded?.let { return it.seriesOverview?.takeIf { o -> o.isNotBlank() } }
            if (item.type != BaseItemKind.SEASON) return null
            val seriesId = item.data.seriesId ?: return null
            val cached = cached(seriesId)
            if (cached == null) load(seriesId) { if (it.isNotBlank()) onLoaded() }
            return cached?.takeIf { it.isNotBlank() }
        }

        /** Fetches [seriesId]'s overview unless it's in or being fetched; [onLoaded] gets it on the main thread */
        internal fun load(
            seriesId: UUID,
            onLoaded: (String) -> Unit,
        ) {
            val user =
                synchronized(lock) {
                    val user = forCurrentUser()
                    if (seriesId in overviews) return
                    failedAt[seriesId]?.let { if (clock() - it < RETRY_AFTER.inWholeMilliseconds) return }
                    val waiters = waiting[seriesId]
                    if (waiters != null) {
                        waiters += onLoaded
                        return
                    }
                    waiting[seriesId] = mutableListOf(onLoaded)
                    user
                }
            scope.launch(WholphinDispatchers.IO) {
                var overview: String? = null
                try {
                    overview =
                        try {
                            api.userLibraryApi
                                .getItem(itemId = seriesId)
                                .content.overview
                                .orEmpty()
                        } catch (ex: InvalidStatusException) {
                            // Gone, or not the member's to see: none to give
                            if (ex.status == 404) "" else throw ex
                        }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.w(ex, "Couldn't get the overview of show %s", seriesId)
                }
                val text = overview
                val waiters =
                    synchronized(lock) {
                        // Kept only for the profile it was asked for
                        if (userId == user) {
                            if (text != null) overviews[seriesId] = text else failedAt[seriesId] = clock()
                        }
                        waiting.remove(seriesId).orEmpty()
                    }
                if (text != null) withContext(WholphinDispatchers.Main) { waiters.forEach { it(text) } }
            }
        }

        companion object {
            /** Shows' overviews kept at most */
            private const val MAX_SHOWS = 500

            /** A show whose overview couldn't be had is asked for again after this long */
            val RETRY_AFTER = 1.minutes
        }
    }

/** Gives Views the app's [ShowOverviews] */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface ShowOverviewsEntryPoint {
    fun showOverviews(): ShowOverviews
}

/** The app's [ShowOverviews] singleton, for Views */
fun showOverviews(context: Context): ShowOverviews =
    EntryPointAccessors.fromApplication(context.applicationContext, ShowOverviewsEntryPoint::class.java).showOverviews()
