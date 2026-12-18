package com.github.damontecres.wholphin.ui.detail.movie

import com.github.damontecres.wholphin.data.ChosenStreams
import com.github.damontecres.wholphin.data.ExtrasItem
import com.github.damontecres.wholphin.data.TrackChoiceFreshness
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.Chapter
import com.github.damontecres.wholphin.data.model.DiscoverItem
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.Person
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.data.model.Trailer
import org.jellyfin.sdk.model.api.UserPolicy
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The movie pages an adult profile was shown in the last 30 seconds, kept in memory only (navigation speed plan,
 * December 2026).
 *
 * Going Back to a library and opening the same movie again built a new page that waited for the server before Play
 * could take focus: 359 ms at the median on the household Shield (December 16). With this the new page shows the
 * header and buttons this profile was shown moments ago, while the same server read, track lookup and access check
 * run again. The fresh read replaces the page, or an error page does when the title can no longer be read.
 *
 * What it never does:
 * - serve another server, profile, policy, rating ceiling, session epoch or title ([Key]);
 * - serve a kid or unknown profile (the view model never asks);
 * - outlive a write: any request other than a read, and opening playback, move [com.github.damontecres.wholphin.services.HomeFreshness],
 *   and a stamp taken before that move is stale;
 * - let an action skip the fresh read: Play, edits, More and the theme song wait for it, and Delete and Trailer
 *   appear only after it;
 * - show rows (cast, chapters, extras, More like this) before the fresh read returned exactly the movie they were
 *   loaded for. Rows carry their own stamp, which only a complete set of row requests earns, so a re-read movie does
 *   not renew them.
 */
@Singleton
class MovieDetailsMemory
    @Inject
    constructor() {
        /** Everything a page's access depends on, and the title */
        data class Key(
            val serverId: UUID,
            val userId: UUID,
            val rowId: Int,
            val policyState: PolicyState,
            val maxParentalRating: Int?,
            val epoch: Long,
            val itemId: UUID,
            val policy: UserPolicy,
        ) {
            companion object {
                fun of(
                    user: JellyfinUser,
                    epoch: Long,
                    itemId: UUID,
                    policy: UserPolicy,
                ) = Key(user.serverId, user.id, user.rowId, user.policyState, user.maxParentalRating, epoch, itemId, policy)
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
                maxAgeNanos: Long = REUSE_NANOS,
            ) = changes == mark && now - startedNanos in 0 until maxAgeNanos
        }

        /** A complete set of optional rows, loaded for [movie] */
        data class Rows(
            val movie: BaseItem,
            val trailers: List<Trailer>,
            val chapters: List<Chapter>,
            val people: List<Person>,
            val extras: List<ExtrasItem>,
            val similar: List<BaseItem>,
            val discovered: List<DiscoverItem>,
            val stamp: Stamp,
        )

        /** The last server read of a movie page, its track choice, and its rows when loaded for that same movie */
        data class Snapshot(
            val movie: BaseItem,
            val stamp: Stamp,
            val rows: Rows? = null,
            val chosenStreams: ChosenStreams? = null,
            val trackChoiceMark: Long = 0L,
        )

        internal var nanoTime: () -> Long = System::nanoTime

        private val pages =
            object : LinkedHashMap<Key, Snapshot>(MAX_PAGES + 1, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Snapshot>?) = size > MAX_PAGES
            }

        /**
         * The page last read for [key], when that read began less than 30 seconds ago and nothing changed since
         * ([mark] is the current HomeFreshness mark). Its rows come with it only when they are as fresh, and its
         * cached [ChosenStreams] only when [TrackChoiceFreshness] has not moved.
         */
        @Synchronized
        fun get(
            key: Key,
            mark: Long,
            trackChoiceMark: Long = TrackChoiceFreshness.mark(),
        ): Snapshot? {
            val snapshot = pages[key] ?: return null
            val now = nanoTime()
            if (!snapshot.stamp.isFresh(now, mark)) {
                pages.remove(key)
                return null
            }
            return snapshot.copy(
                rows = snapshot.rows?.takeIf { it.stamp.isFresh(now, mark) },
                chosenStreams = snapshot.chosenStreams?.takeIf { snapshot.trackChoiceMark == trackChoiceMark },
            )
        }

        /** The server returned [movie] for a read that began at [stamp]. Rows loaded for an identical movie stay. */
        @Synchronized
        fun verified(
            key: Key,
            movie: BaseItem,
            stamp: Stamp,
            chosenStreams: ChosenStreams? = null,
            trackChoiceMark: Long = TrackChoiceFreshness.mark(),
        ) {
            val old = pages[key]
            if (old != null && old.stamp.startedNanos - stamp.startedNanos > 0) return
            pages[key] =
                Snapshot(
                    movie = movie,
                    stamp = stamp,
                    rows = old?.rows?.takeIf { it.movie == movie },
                    chosenStreams = chosenStreams,
                    trackChoiceMark = trackChoiceMark,
                )
        }

        /** Updates only the cached [ChosenStreams] after an in-page version/track edit on the same movie. */
        @Synchronized
        fun updateChosenStreams(
            key: Key,
            movie: BaseItem,
            chosenStreams: ChosenStreams?,
            trackChoiceMark: Long = TrackChoiceFreshness.mark(),
        ) {
            val old = pages[key] ?: return
            if (old.movie != movie) return
            pages[key] = old.copy(chosenStreams = chosenStreams, trackChoiceMark = trackChoiceMark)
        }

        /** Every optional row request for [Rows.movie] succeeded. Kept only while that is still the page's movie. */
        @Synchronized
        fun rowsLoaded(
            key: Key,
            rows: Rows,
        ) {
            val old = pages[key] ?: return
            if (old.movie != rows.movie) return
            if (old.rows != null && old.rows.stamp.startedNanos - rows.stamp.startedNanos > 0) return
            pages[key] = old.copy(rows = rows)
        }

        @Synchronized
        fun forget(key: Key) {
            pages.remove(key)
        }

        /** Drop every page of another session epoch. Each new movie page calls this, a kid's included. */
        @Synchronized
        fun retainEpoch(epoch: Long) {
            pages.keys.removeAll { it.epoch != epoch }
        }

        companion object {
            internal const val REUSE_NANOS = 30_000_000_000L
            internal const val MAX_PAGES = 4
        }
    }

/**
 * Adult-only in-memory cache for recently visited series detail pages (60s TTL, LRU max 4).
 * Uses [MovieDetailsMemory.Key] so server/user/rowId/policy/rating ceiling/epoch/itemId are strictly isolated,
 * and never serves kid or unknown profiles.
 */
@Singleton
class SeriesDetailsMemory
    @Inject
    constructor() {
        data class Rows(
            val series: BaseItem,
            val seasons: List<BaseItem>?,
            val trailers: List<Trailer>,
            val people: List<Person>,
            val extras: List<ExtrasItem>,
            val similar: List<BaseItem>,
            val discovered: List<DiscoverItem>,
            val stamp: MovieDetailsMemory.Stamp,
        )

        data class Snapshot(
            val series: BaseItem,
            val stamp: MovieDetailsMemory.Stamp,
            val rows: Rows? = null,
        )

        internal var nanoTime: () -> Long = System::nanoTime

        private val pages =
            object : LinkedHashMap<MovieDetailsMemory.Key, Snapshot>(MAX_PAGES + 1, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<MovieDetailsMemory.Key, Snapshot>?) = size > MAX_PAGES
            }

        @Synchronized
        fun get(
            key: MovieDetailsMemory.Key,
            mark: Long,
        ): Snapshot? {
            val snapshot = pages[key] ?: return null
            val now = nanoTime()
            if (!snapshot.stamp.isFresh(now, mark, REUSE_NANOS)) {
                pages.remove(key)
                return null
            }
            return snapshot.copy(rows = snapshot.rows?.takeIf { it.stamp.isFresh(now, mark, REUSE_NANOS) })
        }

        @Synchronized
        fun verified(
            key: MovieDetailsMemory.Key,
            series: BaseItem,
            stamp: MovieDetailsMemory.Stamp,
        ) {
            val old = pages[key]
            if (old != null && old.stamp.startedNanos - stamp.startedNanos > 0) return
            pages[key] = Snapshot(series, stamp, old?.rows?.takeIf { it.series == series })
        }

        @Synchronized
        fun rowsLoaded(
            key: MovieDetailsMemory.Key,
            rows: Rows,
        ) {
            val old = pages[key] ?: return
            if (old.series != rows.series) return
            if (old.rows != null && old.rows.stamp.startedNanos - rows.stamp.startedNanos > 0) return
            pages[key] = old.copy(rows = rows)
        }

        @Synchronized
        fun forget(key: MovieDetailsMemory.Key) {
            pages.remove(key)
        }

        @Synchronized
        fun retainEpoch(epoch: Long) {
            pages.keys.removeAll { it.epoch != epoch }
        }

        companion object {
            internal const val REUSE_NANOS = 60_000_000_000L
            internal const val MAX_PAGES = 4
        }
    }

/**
 * Adult-only in-memory cache for recently visited episode detail pages (60s TTL, LRU max 4).
 */
@Singleton
class EpisodeDetailsMemory
    @Inject
    constructor() {
        data class Snapshot(
            val episode: BaseItem,
            val stamp: MovieDetailsMemory.Stamp,
            val chosenStreams: ChosenStreams? = null,
            val trackChoiceMark: Long = 0L,
        )

        internal var nanoTime: () -> Long = System::nanoTime

        private val pages =
            object : LinkedHashMap<MovieDetailsMemory.Key, Snapshot>(MAX_PAGES + 1, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<MovieDetailsMemory.Key, Snapshot>?) = size > MAX_PAGES
            }

        @Synchronized
        fun get(
            key: MovieDetailsMemory.Key,
            mark: Long,
            trackChoiceMark: Long = TrackChoiceFreshness.mark(),
        ): Snapshot? {
            val snapshot = pages[key] ?: return null
            val now = nanoTime()
            if (!snapshot.stamp.isFresh(now, mark, REUSE_NANOS)) {
                pages.remove(key)
                return null
            }
            return snapshot.copy(chosenStreams = snapshot.chosenStreams?.takeIf { snapshot.trackChoiceMark == trackChoiceMark })
        }

        @Synchronized
        fun verified(
            key: MovieDetailsMemory.Key,
            episode: BaseItem,
            stamp: MovieDetailsMemory.Stamp,
            chosenStreams: ChosenStreams? = null,
            trackChoiceMark: Long = TrackChoiceFreshness.mark(),
        ) {
            val old = pages[key]
            if (old != null && old.stamp.startedNanos - stamp.startedNanos > 0) return
            pages[key] = Snapshot(episode, stamp, chosenStreams, trackChoiceMark)
        }

        @Synchronized
        fun forget(key: MovieDetailsMemory.Key) {
            pages.remove(key)
        }

        @Synchronized
        fun retainEpoch(epoch: Long) {
            pages.keys.removeAll { it.epoch != epoch }
        }

        companion object {
            internal const val REUSE_NANOS = 60_000_000_000L
            internal const val MAX_PAGES = 4
        }
    }

/**
 * Adult-only in-memory cache for recently visited person detail pages (60s TTL, LRU max 4).
 */
@Singleton
class PersonDetailsMemory
    @Inject
    constructor() {
        data class Snapshot(
            val person: BaseItem,
            val stamp: MovieDetailsMemory.Stamp,
        )

        internal var nanoTime: () -> Long = System::nanoTime

        private val pages =
            object : LinkedHashMap<MovieDetailsMemory.Key, Snapshot>(MAX_PAGES + 1, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<MovieDetailsMemory.Key, Snapshot>?) = size > MAX_PAGES
            }

        @Synchronized
        fun get(
            key: MovieDetailsMemory.Key,
            mark: Long,
        ): Snapshot? {
            val snapshot = pages[key] ?: return null
            val now = nanoTime()
            if (!snapshot.stamp.isFresh(now, mark, REUSE_NANOS)) {
                pages.remove(key)
                return null
            }
            return snapshot
        }

        @Synchronized
        fun verified(
            key: MovieDetailsMemory.Key,
            person: BaseItem,
            stamp: MovieDetailsMemory.Stamp,
        ) {
            val old = pages[key]
            if (old != null && old.stamp.startedNanos - stamp.startedNanos > 0) return
            pages[key] = Snapshot(person, stamp)
        }

        @Synchronized
        fun forget(key: MovieDetailsMemory.Key) {
            pages.remove(key)
        }

        @Synchronized
        fun retainEpoch(epoch: Long) {
            pages.keys.removeAll { it.epoch != epoch }
        }

        companion object {
            internal const val REUSE_NANOS = 60_000_000_000L
            internal const val MAX_PAGES = 4
        }
    }
