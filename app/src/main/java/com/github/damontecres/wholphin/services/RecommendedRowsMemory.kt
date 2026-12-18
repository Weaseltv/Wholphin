package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.util.HomeRowLoadingState
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What each library's Recommended tab (Movies, TV Shows, ...) showed last time, kept in memory until the app closes
 * (speed plan, owner feedback 2026-11-11).
 *
 * Opening a library from the side menu builds a new page every time, and its rows take the server seconds (TV Shows'
 * Just Released was 12 s on the owner's Shield). With this the page shows the last rows at once and each row is
 * replaced in place when its fresh answer arrives.
 *
 * Nothing is written to disk, so the first visit after the app starts still waits for the server. The caller leaves
 * kid sessions out: a kid's rows are filtered by rules that can change between visits.
 */
@Singleton
class RecommendedRowsMemory
    @Inject
    constructor() {
        // A partial page can contain a mixture of new answers, old fallback cards and pending rows.
        // Only a successful fetch earns a stamp. Copying a page or focusing a card never renews it.
        data class VerifiedRow(
            val startedNanos: Long,
            val changes: Long,
            val serviceCode: String? = null,
        ) {
            fun isFresh(
                now: Long,
                mark: Long,
            ) = changes == mark && now - startedNanos in 0 until REUSE_NANOS

            // A rebuilt library would already bind the same snapshot and immediately
            // refresh any expired row. Keep its view through that refresh instead.
            fun canKeepView(
                now: Long,
                mark: Long,
            ) = changes == mark && now - startedNanos in 0 until KEEP_VIEW_NANOS
        }

        data class Page(
            val rows: List<HomeRowLoadingState>,
            val mainLibraryRows: Boolean,
            val verified: Map<Int, VerifiedRow> = emptyMap(),
        ) {
            fun reusable(
                index: Int,
                now: Long,
                changes: Long,
                serviceCode: String? = null,
            ): Boolean {
                val stamp = verified[index] ?: return false
                return rows.getOrNull(index) is HomeRowLoadingState.Success &&
                    stamp.serviceCode == serviceCode && stamp.isFresh(now, changes)
            }
        }

        internal var nanoTime: () -> Long = System::nanoTime

        private val pages =
            com.google.common.cache.CacheBuilder
                .newBuilder()
                .maximumSize(6)
                .expireAfterWrite(5, java.util.concurrent.TimeUnit.MINUTES)
                .build<String, Page>()

        private val selections =
            com.google.common.cache.CacheBuilder
                .newBuilder()
                .maximumSize(6)
                .expireAfterWrite(5, java.util.concurrent.TimeUnit.MINUTES)
                .build<String, Pair<Int, UUID>>()

        fun selection(key: String) = selections.getIfPresent(key)

        fun rememberSelection(
            key: String,
            row: Int,
            id: UUID,
        ) {
            selections.put(key, row to id)
        }

        /** [key] names the server, the profile and the library */
        fun get(key: String): Page? = pages.getIfPresent(key)

        fun forget(key: String) {
            pages.invalidate(key)
            selections.invalidate(key)
        }

        fun put(
            key: String,
            page: Page,
        ) {
            pages.put(key, page)
        }

        fun putIfAbsent(
            key: String,
            page: Page,
        ): Boolean {
            if (pages.getIfPresent(key) != null) return false
            pages.put(key, page)
            return true
        }

        companion object {
            internal const val REUSE_NANOS = 30_000_000_000L
            internal const val KEEP_VIEW_NANOS = 90_000_000_000L
        }
    }
