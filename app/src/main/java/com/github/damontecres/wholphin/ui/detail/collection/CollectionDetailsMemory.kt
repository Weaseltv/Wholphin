package com.github.damontecres.wholphin.ui.detail.collection

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.GetItemsFilter
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.ui.data.SortAndDirection
import com.github.damontecres.wholphin.util.RequestPager
import org.jellyfin.sdk.model.api.UserPolicy
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Non-streaming collection (BoxSet) pages an adult profile viewed in the last 90 seconds, kept in
 * memory only. Mirrors [com.github.damontecres.wholphin.ui.detail.movie.MovieDetailsMemory].
 *
 * Strictly adult-only: keyed by server, user, profile rowId, policyState, maxParentalRating,
 * session epoch, itemId, policy, sort, filter and separateTypes, and validated against
 * [com.github.damontecres.wholphin.services.HomeFreshness]. Never serves kid or unknown sessions.
 */
@Singleton
class CollectionDetailsMemory
    @Inject
    constructor() {
        data class Key(
            val serverId: UUID,
            val userId: UUID,
            val rowId: Int,
            val policyState: PolicyState,
            val maxParentalRating: Int?,
            val epoch: Long,
            val itemId: UUID,
            val policy: UserPolicy,
            val sortAndDirection: SortAndDirection,
            val itemFilter: GetItemsFilter,
            val separateTypes: Boolean,
        ) {
            companion object {
                fun of(
                    user: JellyfinUser,
                    epoch: Long,
                    itemId: UUID,
                    policy: UserPolicy,
                    sortAndDirection: SortAndDirection,
                    itemFilter: GetItemsFilter,
                    separateTypes: Boolean,
                ) = Key(
                    serverId = user.serverId,
                    userId = user.id,
                    rowId = user.rowId,
                    policyState = user.policyState,
                    maxParentalRating = user.maxParentalRating,
                    epoch = epoch,
                    itemId = itemId,
                    policy = policy,
                    sortAndDirection = sortAndDirection,
                    itemFilter = itemFilter,
                    separateTypes = separateTypes,
                )
            }
        }

        /** When a successful read began: [changes] is the [com.github.damontecres.wholphin.services.HomeFreshness] mark then */
        data class Stamp(
            val changes: Long,
            val startedNanos: Long,
        ) {
            fun isFresh(
                now: Long,
                mark: Long,
            ) = changes == mark && now - startedNanos in 0 until REUSE_NANOS
        }

        data class Snapshot(
            val collection: BaseItem,
            val logoImageUrl: String?,
            val window: RequestPager.Window<BaseItem>?,
            val stamp: Stamp,
            /** Whether [window]'s titles were asked for with their wide artwork */
            val wideImages: Boolean = false,
        )

        internal var nanoTime: () -> Long = System::nanoTime

        private val pages =
            object : LinkedHashMap<Key, Snapshot>(MAX_PAGES + 1, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Snapshot>?) = size > MAX_PAGES
            }

        @Synchronized
        fun get(
            key: Key,
            mark: Long,
        ): Snapshot? {
            val snapshot = pages[key] ?: return null
            val now = nanoTime()
            if (!snapshot.stamp.isFresh(now, mark)) {
                pages.remove(key)
                return null
            }
            return snapshot
        }

        @Synchronized
        fun put(
            key: Key,
            snapshot: Snapshot,
        ) {
            val old = pages[key]
            if (old != null && old.stamp.startedNanos - snapshot.stamp.startedNanos > 0) return
            pages[key] = snapshot
        }

        @Synchronized
        fun forget(key: Key) {
            pages.remove(key)
        }

        @Synchronized
        fun forgetItem(itemId: UUID) {
            pages.keys.removeAll { it.itemId == itemId }
        }

        /** Drop every page of another session epoch. Each new collection page calls this, a kid's included. */
        @Synchronized
        fun retainEpoch(epoch: Long) {
            pages.keys.removeAll { it.epoch != epoch }
        }

        companion object {
            internal const val REUSE_NANOS = 90_000_000_000L
            internal const val MAX_PAGES = 6
        }
    }
